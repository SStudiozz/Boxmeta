#include "LLMInference.h"
#include <chrono>
#include <android/log.h>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <sstream>
#include <cmath>
#include <algorithm>
#include <cctype>
#include <cstdio>
#include <dirent.h>
#include <fstream>
#include <iterator>
#include <sstream>
#include <sys/stat.h>
#include <utime.h>

#include <cstdint>

#define TAG "[offlineLLM-Cpp]"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

void
LLMInference::loadModel(const char *model_path, float minP, float temperature, float topP, int topK,
                        float repeatPenalty, bool storeChats, long contextSize, int maxBatchSize,
                        int nGpuLayers, const char *chatTemplate, int nThreads, int nThreadsBatch,
                        bool useMmap, bool useMlock, bool useQ8KvCache, const char *cacheDirectory) {
    LOGi("loading model with"
         "\n\tmodel_path = %s"
         "\n\tminP = %f"
         "\n\ttemperature = %f"
         "\n\ttopP = %f"
         "\n\ttopK = %d"
         "\n\trepeatPenalty = %f"
         "\n\tstoreChats = %d"
         "\n\tcontextSize = %li"
         "\n\tnThreads = %d"
         "\n\tnThreadsBatch = %d"
         "\n\tuseMmap = %d"
         "\n\tuseMlock = %d",
         model_path, minP, temperature, topP, topK, repeatPenalty, storeChats, contextSize,
         nThreads, nThreadsBatch, useMmap, useMlock);

    ggml_backend_load_all();

    llama_model_params model_params = llama_model_default_params();
    model_params.use_mmap = useMmap;
    model_params.use_mlock = useMlock;
    model_params.n_gpu_layers = nGpuLayers;
    LOGi("llama.cpp requested GPU layers = %d (-1 means all)", nGpuLayers);
    _model = llama_model_load_from_file(model_path, model_params);
    if (!_model) {
        LOGe("failed to load model from %s", model_path);
        throw std::runtime_error("loadModel() failed");
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = contextSize;
    // User-configurable prompt batch cap, bounded independently from n_ctx.
    // Keep the native limit aligned with the imported-GGUF settings slider (32–4096).
    const long safeBatchSize = std::max<long>(32L, std::min<long>(maxBatchSize, 4096L));
    _nBatch = static_cast<uint32_t>(std::min<long>(contextSize, safeBatchSize));
    ctx_params.n_batch = _nBatch;
    LOGi("llama batch size = %u (requested max = %d)", ctx_params.n_batch, maxBatchSize);
    ctx_params.n_threads = nThreads;
    ctx_params.n_threads_batch = nThreadsBatch;
    if (useQ8KvCache) {
        ctx_params.type_k = GGML_TYPE_Q8_0;
        ctx_params.type_v = GGML_TYPE_Q8_0;
    }
    LOGi("Q8 KV cache = %d", useQ8KvCache ? 1 : 0);
    ctx_params.no_perf = true;
    _ctx = llama_init_from_model(_model, ctx_params);
    if (!_ctx) {
        LOGe("llama_new_context_with_model() returned null");
        throw std::runtime_error("llama_new_context_with_model() returned null");
    }

    // Allocate one reusable batch at the configured capacity. Prompt prefill is
    // split into chunks no larger than this capacity; decode remains one token.
    _batch = new llama_batch();
    *_batch = llama_batch_init(static_cast<int32_t>(_nBatch), 0, 1);

    llama_sampler_chain_params sampler_params = llama_sampler_chain_default_params();
    sampler_params.no_perf = true;
    _sampler = llama_sampler_chain_init(sampler_params);

    if (repeatPenalty > 1.0f) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_penalties(256, repeatPenalty, 0.0f, 0.0f));
    }

    if (topK > 0) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_top_k(topK));
    }

    if (topP < 1.0f) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_top_p(topP, 1));
    }

    if (minP > 0.0f) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_min_p(minP, 1));
    }

    llama_sampler_chain_add(_sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(_sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    _formattedMessages = std::vector<char>(llama_n_ctx(_ctx));
    _messages.clear();

    if (chatTemplate == nullptr || strlen(chatTemplate) == 0) {
        _chatTemplate = llama_model_chat_template(_model, nullptr);
    } else {
        _chatTemplate = strdup(chatTemplate);
    }
    
    if (_chatTemplate != nullptr) {
        std::string tmpl(_chatTemplate);
        if (tmpl.find("gemma") != std::string::npos || 
            tmpl.find("<start_of_turn>") != std::string::npos ||
            tmpl.find("<turn|") != std::string::npos) {
            _assistantRole = "model";
        } else {
            _assistantRole = "assistant";
        }
    }

    this->_storeChats = storeChats;

    // Persistent snapshots are stored in app-private no-backup storage.
    _cacheDirectory = cacheDirectory == nullptr ? "" : cacheDirectory;
    if (!_cacheDirectory.empty() && _storeChats) {
        mkdir(_cacheDirectory.c_str(), 0700);
        struct stat modelStat{};
        if (stat(model_path, &modelStat) == 0) {
            // A small head/tail content fingerprint catches replacements even when
            // a model is copied over a file with preserved size and timestamp.
            std::ifstream modelFile(model_path, std::ios::binary);
            if (modelFile) {
                std::vector<char> sample(64 * 1024);
                unsigned long long sampleHash = 1469598103934665603ULL;
                auto hashSample = [&sampleHash](const char *bytes, std::streamsize count) {
                    for (std::streamsize i = 0; i < count; ++i) {
                        sampleHash ^= static_cast<unsigned char>(bytes[i]);
                        sampleHash *= 1099511628211ULL;
                    }
                };
                modelFile.read(sample.data(), static_cast<std::streamsize>(sample.size()));
                hashSample(sample.data(), modelFile.gcount());
                modelFile.clear();
                const off_t tailOffset = std::max<off_t>(
                    0, modelStat.st_size - static_cast<off_t>(sample.size()));
                modelFile.seekg(tailOffset, std::ios::beg);
                modelFile.read(sample.data(), static_cast<std::streamsize>(sample.size()));
                hashSample(sample.data(), modelFile.gcount());

                std::ostringstream identity;
                identity << "box-llama-kv-v3|llama.cpp@408225bb1a63faef725685515cfe583fcc964d09|"
                         << model_path << '|' << modelStat.st_dev << '|' << modelStat.st_ino << '|'
                         << modelStat.st_size << '|' << modelStat.st_mtime << '|' << sampleHash << '|'
                         << llama_n_ctx(_ctx) << '|' << _nBatch << '|' << nThreads
                         << "|q8kv=" << (useQ8KvCache ? 1 : 0) << '|'
                         << (_chatTemplate == nullptr ? "" : _chatTemplate) << '|'
                         << _assistantRole;
                _cacheIdentity = identity.str();
            }
        }
    }
}

void
LLMInference::addChatMessage(const char *message, const char *role) {
    const char* actualRole = role;
    if (strcmp(role, "assistant") == 0) {
        actualRole = _assistantRole.c_str();
    }
    _messages.push_back({strdup(actualRole), strdup(message)});
}

void
LLMInference::setConversationState(
        const char *sessionId,
        const std::vector<std::pair<std::string, std::string>> &messages) {
    for (llama_chat_message &message : _messages) {
        free(const_cast<char *>(message.role));
        free(const_cast<char *>(message.content));
    }
    _messages.clear();

    std::string safeId;
    if (sessionId != nullptr) {
        for (unsigned char c : std::string(sessionId)) {
            if (safeId.size() >= 128) break;
            safeId.push_back((std::isalnum(c) || c == '-' || c == '_') ? c : '_');
        }
    }
    _cacheFilePath = (_cacheDirectory.empty() || safeId.empty())
        ? "" : _cacheDirectory + "/" + safeId + ".state";

    for (const auto &message : messages) {
        addChatMessage(message.second.c_str(), message.first.c_str());
    }
}

float
LLMInference::getResponseGenerationTime() const {
    if (_responseGenerationTime == 0) return 0.0f;
    return (float) _responseNumTokens / (_responseGenerationTime / 1e6);
}

float
LLMInference::getPromptProcessingSpeed() const {
    if (_promptPrefillTime <= 0) return 0.0f;
    return static_cast<float>(_promptNumTokens) /
        (static_cast<float>(_promptPrefillTime) / 1e6f);
}

void
LLMInference::clearPersistentCacheForSession(const char *sessionId) {
    if (sessionId == nullptr || _cacheDirectory.empty()) return;
    std::string safeId;
    for (unsigned char c : std::string(sessionId)) {
        if (safeId.size() >= 128) break;
        safeId.push_back((std::isalnum(c) || c == '-' || c == '_') ? c : '_');
    }
    if (safeId.empty()) return;
    const std::string statePath = _cacheDirectory + "/" + safeId + ".state";
    std::remove(statePath.c_str());
    std::remove((statePath + ".meta").c_str());
    std::remove((statePath + ".tmp").c_str());
    std::remove((statePath + ".meta.tmp").c_str());
    // The active in-memory prefix can outlive a switch to another selected
    // conversation, so invalidate it by active path as well as selected path.
    if (_cacheFilePath == statePath || _activeCacheFilePath == statePath) {
        if (_ctx) llama_memory_clear(llama_get_memory(_ctx), false);
        _kvTokens.clear();
        _activeCacheFilePath.clear();
        _promptStartPosition = 0;
        _nextTokenPosition = 0;
        _promptPrefillComplete = false;
        _contextLimitReached = false;
        _nCtxUsed = 0;
        if (_batch) common_batch_clear(*_batch);
    }
}

void
LLMInference::clearAllPersistentCache() {
    if (!_cacheDirectory.empty()) {
        DIR *directory = opendir(_cacheDirectory.c_str());
        if (directory != nullptr) {
            struct dirent *entry;
            while ((entry = readdir(directory)) != nullptr) {
                if (entry->d_name[0] == '.') continue;
                const std::string path = _cacheDirectory + "/" + entry->d_name;
                std::remove(path.c_str());
            }
            closedir(directory);
        }
    }
    if (_ctx) llama_memory_clear(llama_get_memory(_ctx), false);
    _kvTokens.clear();
    _activeCacheFilePath.clear();
    _cacheFilePath.clear();
    _promptStartPosition = 0;
    _nextTokenPosition = 0;
    _promptPrefillComplete = false;
    _contextLimitReached = false;
    _nCtxUsed = 0;
    if (_batch) common_batch_clear(*_batch);
}

int
LLMInference::getContextSizeUsed() const {
    return _nCtxUsed;
}

void
LLMInference::startCompletion(const char *query, int maxNewTokens) {
    if (maxNewTokens < 1 || maxNewTokens > 4096) {
        throw std::runtime_error("Maximum new tokens must be between 1 and 4096");
    }
    _maxNewTokens = maxNewTokens;
    if (!_storeChats) {
        // This mode is single-turn: discard both the formatted buffer and the
        // retained message strings so prior requests cannot leak into the prompt.
        for (llama_chat_message &message : _messages) {
            free(const_cast<char *>(message.role));
            free(const_cast<char *>(message.content));
        }
        _messages.clear();
        _formattedMessages.clear();
        _formattedMessages = std::vector<char>(llama_n_ctx(_ctx));
    }
    _responseGenerationTime = 0;
    _responseNumTokens = 0;
    _promptPrefillTime = 0;
    _promptNumTokens = 0;
    _response.clear();
    _cacheResponseTokens.clear();
    _stopSequenceTail.clear();
    _generationTokenCount = 0;
    _generationLimitReached = false;
    _pendingCompletionMarker.clear();
    
    // Profile prompt construction separately from model prefill and token decode.
    // This lets device logs show whether long-chat latency is CPU-side formatting,
    // tokenization, or actual transformer work without logging prompt contents.
    int64_t promptFormatUs = 0;
    int64_t promptTokenizeUs = 0;
    size_t promptChars = 0;
    std::string queryString(query);
    if (queryString.find("<turn|") != std::string::npos || queryString.find("<start_of_turn>") != std::string::npos) {
         const auto tokenizeStart = ggml_time_us();
         _promptTokens = common_tokenize(llama_model_get_vocab(_model), queryString, true, true);
         promptTokenizeUs = ggml_time_us() - tokenizeStart;
         promptChars = queryString.size();
    } else {
        const auto formatStart = ggml_time_us();
        addChatMessage(query, "user");

        int new_len = llama_chat_apply_template(
            _chatTemplate,
            _messages.data(),
            _messages.size(),
            true,
            _formattedMessages.data(),
            _formattedMessages.size()
        );
        if (new_len > (int)_formattedMessages.size()) {
            _formattedMessages.resize(new_len);
            new_len = llama_chat_apply_template(
                _chatTemplate,
                _messages.data(),
                _messages.size(),
                true,
                _formattedMessages.data(),
                _formattedMessages.size()
            );
        }

        std::string prompt;
        if (new_len < 0) {
            LOGe("llama_chat_apply_template() failed, using fallback formatting");
            std::stringstream fallback;
            for (auto &msg : _messages) {
                fallback << msg.role << ": " << msg.content << "\n";
            }
            fallback << _assistantRole << ":";
            prompt = fallback.str();
        } else {
            prompt.assign(_formattedMessages.data(), static_cast<size_t>(new_len));
        }
        promptFormatUs = ggml_time_us() - formatStart;
        promptChars = prompt.size();

        const auto tokenizeStart = ggml_time_us();
        _promptTokens = common_tokenize(llama_model_get_vocab(_model), prompt, true, true);
        promptTokenizeUs = ggml_time_us() - tokenizeStart;
    }

    if (_promptTokens.empty()) {
        throw std::runtime_error("Prompt produced no tokens");
    }
    LOGi("prompt pipeline: format=%.3f ms tokenize=%.3f ms chars=%zu tokens=%zu",
         promptFormatUs / 1000.0, promptTokenizeUs / 1000.0,
         promptChars, _promptTokens.size());

    // Restore a compatible KV snapshot and reuse its longest exact prompt prefix.
    const bool restored = loadPersistentCache();
    if (!restored) {
        llama_memory_clear(llama_get_memory(_ctx), false);
        _kvTokens.clear();
        _activeCacheFilePath.clear();
        _promptStartPosition = 0;
    } else {
        _promptStartPosition = static_cast<llama_pos>(_kvTokens.size());
    }
    _nextTokenPosition = static_cast<llama_pos>(_promptTokens.size());
    _promptPrefillComplete = restored &&
        _promptStartPosition == static_cast<llama_pos>(_promptTokens.size());
    LOGi("prompt cache: restored=%d prefix_tokens=%lld pending_prefill_tokens=%zu",
         restored ? 1 : 0, static_cast<long long>(_promptStartPosition),
         _promptTokens.size() - static_cast<size_t>(_promptStartPosition));
    _contextLimitReached = false;
    common_batch_clear(*_batch);
}

bool
LLMInference::_isValidUtf8(const char *response) {
    if (!response) {
        return true;
    }
    const unsigned char *bytes = (const unsigned char *) response;
    int num;
    while (*bytes != 0x00) {
        if ((*bytes & 0x80) == 0x00) {
            num = 1;
        } else if ((*bytes & 0xE0) == 0xC0) {
            num = 2;
        } else if ((*bytes & 0xF0) == 0xE0) {
            num = 3;
        } else if ((*bytes & 0xF8) == 0xF0) {
            num = 4;
        } else {
            return false;
        }
        bytes += 1;
        for (int i = 1; i < num; ++i) {
            if ((*bytes & 0xC0) != 0x80) {
                return false;
            }
            bytes += 1;
        }
    }
    return true;
}

bool
LLMInference::loadPersistentCache() {
    if (_cacheFilePath.empty() || _cacheIdentity.empty()) return false;

    // Avoid rereading a potentially large state file when this process already
    // has the same conversation's KV tensors resident in memory.
    if (_activeCacheFilePath == _cacheFilePath && !_kvTokens.empty() &&
        _kvTokens.size() <= _promptTokens.size() &&
        std::equal(_kvTokens.begin(), _kvTokens.end(), _promptTokens.begin())) {
        utime(_cacheFilePath.c_str(), nullptr);
        LOGi("reusing in-memory KV prefix: %zu tokens", _kvTokens.size());
        return true;
    }

    const std::string metaPath = _cacheFilePath + ".meta";
    std::ifstream meta(metaPath, std::ios::binary);
    if (!meta.is_open()) {
        std::remove(_cacheFilePath.c_str());
        return false;
    }
    const std::string storedIdentity((std::istreambuf_iterator<char>(meta)),
                                     std::istreambuf_iterator<char>());
    if (meta.bad() || storedIdentity != _cacheIdentity) {
        std::remove(_cacheFilePath.c_str());
        std::remove(metaPath.c_str());
        return false;
    }

    std::vector<llama_token> cachedTokens(static_cast<size_t>(llama_n_ctx(_ctx)));
    size_t tokenCount = 0;
    bool loaded = false;
    try {
        loaded = llama_state_load_file(_ctx, _cacheFilePath.c_str(), cachedTokens.data(),
                                       cachedTokens.size(), &tokenCount);
    } catch (const std::exception & error) {
        LOGe("discarding unreadable KV snapshot: %s", error.what());
    }
    // The final token is deliberately excluded from snapshots so decoding it
    // after restore reconstructs the logits that llama_state files do not store.
    if (!loaded || tokenCount == 0 || tokenCount >= _promptTokens.size()) {
        llama_memory_clear(llama_get_memory(_ctx), false);
        std::remove(_cacheFilePath.c_str());
        std::remove(metaPath.c_str());
        return false;
    }
    if (!std::equal(cachedTokens.begin(), cachedTokens.begin() + tokenCount,
                    _promptTokens.begin())) {
        llama_memory_clear(llama_get_memory(_ctx), false);
        std::remove(_cacheFilePath.c_str());
        std::remove(metaPath.c_str());
        return false;
    }

    cachedTokens.resize(tokenCount);
    _kvTokens = std::move(cachedTokens);
    _nCtxUsed = static_cast<int>(tokenCount);
    utime(_cacheFilePath.c_str(), nullptr);
    LOGi("restored persistent KV prefix: %zu tokens", tokenCount);
    return true;
}

void
LLMInference::savePersistentCache() {
    if (_cacheFilePath.empty() || _cacheIdentity.empty() || _kvTokens.size() < 2) return;

    // llama_state_save_file persists KV memory, not the last-token logits.
    // Remove the final processed token and omit it from the token list so it
    // is decoded again after restore, producing fresh logits.
    const llama_pos lastPosition = static_cast<llama_pos>(_kvTokens.size() - 1);
    if (llama_memory_seq_pos_max(llama_get_memory(_ctx), 0) != lastPosition ||
        !llama_memory_seq_rm(llama_get_memory(_ctx), 0, lastPosition, -1)) {
        LOGe("skipping KV snapshot: final token could not be removed safely");
        return;
    }
    _kvTokens.pop_back();
    _nextTokenPosition = static_cast<llama_pos>(_kvTokens.size());
    _nCtxUsed = static_cast<int>(llama_memory_seq_pos_max(llama_get_memory(_ctx), 0) + 1);
    if (_kvTokens.empty()) return;

    const std::string tempPath = _cacheFilePath + ".tmp";
    const std::string metaPath = _cacheFilePath + ".meta";
    const std::string metaTempPath = metaPath + ".tmp";
    std::remove(tempPath.c_str());
    std::remove(metaTempPath.c_str());

    bool saved = false;
    try {
        saved = llama_state_save_file(_ctx, tempPath.c_str(), _kvTokens.data(), _kvTokens.size());
    } catch (const std::exception & error) {
        LOGe("failed to save persistent KV state: %s", error.what());
    }
    if (!saved) {
        std::remove(tempPath.c_str());
        return;
    }
    {
        std::ofstream meta(metaTempPath, std::ios::binary | std::ios::trunc);
        meta.write(_cacheIdentity.data(), static_cast<std::streamsize>(_cacheIdentity.size()));
        if (!meta.good()) {
            std::remove(tempPath.c_str());
            std::remove(metaTempPath.c_str());
            return;
        }
    }
    if (std::rename(tempPath.c_str(), _cacheFilePath.c_str()) != 0 ||
        std::rename(metaTempPath.c_str(), metaPath.c_str()) != 0) {
        LOGe("failed to publish persistent KV state");
        std::remove(tempPath.c_str());
        std::remove(metaTempPath.c_str());
        std::remove(_cacheFilePath.c_str());
        std::remove(metaPath.c_str());
        return;
    }
    prunePersistentCache();
    struct stat savedState{};
    _activeCacheFilePath =
        stat(_cacheFilePath.c_str(), &savedState) == 0 ? _cacheFilePath : "";
}

void
LLMInference::prunePersistentCache() {
    if (_cacheDirectory.empty()) return;
    constexpr long long MAX_CACHE_BYTES = 512LL * 1024LL * 1024LL;
    struct CacheEntry { std::string path; long long size; time_t modified; };
    std::vector<CacheEntry> entries;
    long long total = 0;
    DIR *directory = opendir(_cacheDirectory.c_str());
    if (directory == nullptr) return;
    struct dirent *entry;
    while ((entry = readdir(directory)) != nullptr) {
        const std::string name(entry->d_name);
        if (name.size() >= 4 && name.substr(name.size() - 4) == ".tmp") {
            const std::string staleTemp = _cacheDirectory + "/" + name;
            std::remove(staleTemp.c_str());
            continue;
        }
        if (name.size() < 6 || name.substr(name.size() - 6) != ".state") continue;
        const std::string path = _cacheDirectory + "/" + name;
        struct stat info{};
        if (stat(path.c_str(), &info) != 0 || !S_ISREG(info.st_mode)) continue;
        entries.push_back({path, info.st_size, info.st_mtime});
        total += info.st_size;
        struct stat metadataInfo{};
        if (stat((path + ".meta").c_str(), &metadataInfo) == 0 &&
            S_ISREG(metadataInfo.st_mode)) {
            total += metadataInfo.st_size;
        }
    }
    closedir(directory);
    if (total <= MAX_CACHE_BYTES) return;
    std::sort(entries.begin(), entries.end(), [](const CacheEntry &a, const CacheEntry &b) {
        return a.modified < b.modified;
    });
    for (const auto &item : entries) {
        if (total <= MAX_CACHE_BYTES) break;
        if (item.path == _cacheFilePath) continue;
        std::remove(item.path.c_str());
        const std::string metadataPath = item.path + ".meta";
        struct stat metadataInfo{};
        if (stat(metadataPath.c_str(), &metadataInfo) == 0 && S_ISREG(metadataInfo.st_mode)) {
            total -= metadataInfo.st_size;
        }
        std::remove(metadataPath.c_str());
        total -= item.size;
    }
    struct stat current{};
    if (stat(_cacheFilePath.c_str(), &current) == 0) {
        long long currentTotal = current.st_size;
        struct stat currentMetadata{};
        if (stat((_cacheFilePath + ".meta").c_str(), &currentMetadata) == 0 &&
            S_ISREG(currentMetadata.st_mode)) {
            currentTotal += currentMetadata.st_size;
        }
        if (currentTotal > MAX_CACHE_BYTES) {
            std::remove(_cacheFilePath.c_str());
            std::remove((_cacheFilePath + ".meta").c_str());
        }
    }
}

std::string
LLMInference::completionLoop() {
    const uint32_t contextSize = llama_n_ctx(_ctx);

    if (_contextLimitReached) {
        addChatMessage(_response.c_str(), "assistant");
        _response.clear();
        _cacheResponseTokens.clear();
        _stopSequenceTail.clear();
        return "[EOG]";
    }

    if (_generationLimitReached) {
        // Commit the partial answer before returning a private, non-rendered status.
        addChatMessage(_response.c_str(), "assistant");
        _response.clear();
        _cacheResponseTokens.clear();
        _stopSequenceTail.clear();
        _generationLimitReached = false;
        return "[LIMIT]";
    }

    int64_t generationStart = 0;
    if (!_promptPrefillComplete) {
        const auto prefillStart = ggml_time_us();
        if (_promptStartPosition < 0 || _promptTokens.size() > contextSize) {
            throw std::runtime_error("context size reached before prompt prefill");
        }

        // Reuse the restored prefix and prefill only the missing suffix.
        size_t offset = static_cast<size_t>(_promptStartPosition);
        while (offset < _promptTokens.size()) {
            common_batch_clear(*_batch);
            const size_t chunkSize = std::min<size_t>(
                _nBatch, _promptTokens.size() - offset);
            for (size_t i = 0; i < chunkSize; ++i) {
                const size_t promptIndex = offset + i;
                common_batch_add(
                    *_batch,
                    _promptTokens[promptIndex],
                    static_cast<llama_pos>(promptIndex),
                    {0},
                    promptIndex + 1 == _promptTokens.size());
            }
            if (llama_decode(_ctx, *_batch) < 0) {
                throw std::runtime_error("llama_decode() failed during prompt prefill");
            }
            offset += chunkSize;
        }
        const size_t newlyPrefilledTokens =
            _promptTokens.size() - static_cast<size_t>(_promptStartPosition);
        _promptPrefillTime += ggml_time_us() - prefillStart;
        _promptNumTokens += newlyPrefilledTokens;
        _kvTokens.insert(_kvTokens.end(),
                         _promptTokens.begin() + _promptStartPosition,
                         _promptTokens.end());
        _promptPrefillComplete = true;
        _nCtxUsed = llama_memory_seq_pos_max(llama_get_memory(_ctx), 0) + 1;
        // Prompt prefill is complete; generation timing starts after it.
        generationStart = ggml_time_us();
    } else {
        // Include the queued-token decode in generation timing, not just sampling.
        generationStart = ggml_time_us();
        // A restored full-context state includes logits. Decode only when a token is queued.
        if (_batch->n_tokens > 0) {
            const llama_token decodedToken = _batch->token[0];
            if (llama_decode(_ctx, *_batch) < 0) {
                throw std::runtime_error("llama_decode() failed during token generation");
            }
            _kvTokens.push_back(decodedToken);
            _nCtxUsed = llama_memory_seq_pos_max(llama_get_memory(_ctx), 0) + 1;
        } else if (_kvTokens.empty()) {
            throw std::runtime_error("No token available for decode");
        }
    }

    _currToken = llama_sampler_sample(_sampler, _ctx, -1);
    
    // Check if token is EOG or if the text so far contains stop markers
    bool is_eog = llama_vocab_is_eog(llama_model_get_vocab(_model), _currToken);
    
    std::string piece = common_token_to_piece(_ctx, _currToken, true);
    
    // Search only the rolling suffix plus this token piece. The previous
    // cumulative concatenation rescanned all generated text per token.
    static const std::vector<std::string> stop_sequences = {
        "<turn|", "<|turn_end|>", "<turn_end|>", "<start_of_turn>", "<end_of_turn>",
        "<|im_end|>", "<|eot_id|>", "<|endoftext|>", "<|im_start|>", "</s>", "###", "System instruction:"
    };
    static const size_t max_stop_length = []() {
        size_t length = 0;
        for (const auto& stop : stop_sequences) length = std::max(length, stop.size());
        return length;
    }();

    std::string stop_window = _stopSequenceTail;
    stop_window += piece;
    for (const auto& stop : stop_sequences) {
        if (stop_window.find(stop) != std::string::npos) {
            is_eog = true;
            break;
        }
    }

    if (is_eog) {
        // addChatMessage() makes its own copy; strdup() leaked the intermediate.
        addChatMessage(_response.c_str(), "assistant");
        _response.clear();
        _cacheResponseTokens.clear();
        _stopSequenceTail.clear();
        return "[EOG]";
    }

    const size_t keep = max_stop_length > 0 ? max_stop_length - 1 : 0;
    if (stop_window.size() > keep) {
        _stopSequenceTail = stop_window.substr(stop_window.size() - keep);
    } else {
        _stopSequenceTail = std::move(stop_window);
    }

    auto end = ggml_time_us();
    if (generationStart > 0) {
        _responseGenerationTime += (end - generationStart);
    }
    _responseNumTokens += 1;
    ++_generationTokenCount;
    if (_generationTokenCount >= _maxNewTokens) {
        _generationLimitReached = true;
    }
    _cacheResponseTokens += piece;

    // Queue the sampled token for the next decode step. Do not exceed n_ctx;
    // the sampled token can still be returned even when no further KV slot remains.
    if (static_cast<uint32_t>(_nextTokenPosition) >= contextSize) {
        _contextLimitReached = true;
    } else {
        common_batch_clear(*_batch);
        common_batch_add(*_batch, _currToken, _nextTokenPosition, {0}, true);
        ++_nextTokenPosition;
    }

    if (_isValidUtf8(_cacheResponseTokens.c_str())) {
        _response += _cacheResponseTokens;
        std::string valid_utf8_piece = _cacheResponseTokens;
        _cacheResponseTokens.clear();
        return valid_utf8_piece;
    }

    return "";
}

std::string
LLMInference::completionBatch(int maxTokens) {
    if (maxTokens < 1 || maxTokens > 8) {
        throw std::runtime_error("Completion batch must be between 1 and 8 tokens");
    }
    if (!_pendingCompletionMarker.empty()) {
        std::string marker = _pendingCompletionMarker;
        _pendingCompletionMarker.clear();
        return marker;
    }

    const int startingTokenCount = _responseNumTokens;
    const auto batchStart = std::chrono::steady_clock::now();
    std::string output;
    while (_responseNumTokens - startingTokenCount < maxTokens) {
        std::string piece = completionLoop();
        if (piece == "[EOG]" || piece == "[LIMIT]") {
            if (output.empty()) return piece;
            _pendingCompletionMarker = piece;
            return output;
        }
        output += piece;
        // Do not hold UI output behind multiple slow token decodes. Fast devices
        // batch up to maxTokens; slow devices return after ~33 ms or one token.
        if (_responseNumTokens > startingTokenCount &&
            std::chrono::steady_clock::now() - batchStart >= std::chrono::milliseconds(33)) {
            break;
        }
    }
    return output;
}

int
LLMInference::getResponseTokenCount() const {
    return _responseNumTokens;
}

void
LLMInference::stopCompletion() {
    if (_storeChats && !_response.empty()) {
        addChatMessage(_response.c_str(), "assistant");
    }
    _response.clear();
    _cacheResponseTokens.clear();
    _stopSequenceTail.clear();
    _pendingCompletionMarker.clear();
    if (_storeChats) savePersistentCache();
}

LLMInference::~LLMInference() {
    for (llama_chat_message &message: _messages) {
        free(const_cast<char *>(message.role));
        free(const_cast<char *>(message.content));
    }
    if (_ctx) llama_free(_ctx);
    if (_model) llama_model_free(_model);
    if (_batch) {
        llama_batch_free(*_batch);
        delete _batch;
    }
    if (_sampler) llama_sampler_free(_sampler);
    // llama_model_chat_template() and strdup() both return malloc-owned strings.
    // Release the selected template when the inference object is destroyed.
    free(const_cast<char *>(_chatTemplate));
    _chatTemplate = nullptr;
}

std::string
LLMInference::benchModel(int pp, int tg, int pl, int nr) {
    if (pp <= 0 || tg <= 0 || pl <= 0 || nr <= 0) {
        throw std::runtime_error("Benchmark parameters must all be positive");
    }
    if (pp > static_cast<int>(llama_n_ctx(_ctx))) {
        throw std::runtime_error("Benchmark prompt length exceeds the model context");
    }
    // Prevent the parallel lane count from exceeding the allocated batch capacity.
    pl = std::min<int>(pl, static_cast<int>(_nBatch));
    // Benchmark batches use the same configured capacity as normal inference.
    // Keep sequence capacity for the generation benchmark's parallel lanes.
    g_batch     = llama_batch_init(static_cast<int32_t>(_nBatch), 0, pl);
    auto pp_avg = 0.0;
    auto tg_avg = 0.0;
    auto pp_std = 0.0;
    auto tg_std = 0.0;

    int i, j;
    int nri;
    for (nri = 0; nri < nr; nri++) {
        llama_memory_clear(llama_get_memory(this->_ctx), false);

        const auto t_pp_start = ggml_time_us();
        int promptOffset = 0;
        while (promptOffset < pp) {
            common_batch_clear(g_batch);
            const int chunkSize = std::min<int>(
                static_cast<int>(_nBatch), pp - promptOffset);
            for (i = 0; i < chunkSize; i++) {
                const int promptPosition = promptOffset + i;
                common_batch_add(
                    g_batch, 1, promptPosition, { 0 }, promptPosition + 1 == pp);
            }
            if (llama_decode(this->_ctx, g_batch) < 0) {
                LOGe("llama_decode() failed during prompt processing");
                break;
            }
            promptOffset += chunkSize;
        }
        const auto t_pp_end = ggml_time_us();

        llama_memory_clear(llama_get_memory(this->_ctx), false);
        const auto t_tg_start = ggml_time_us();
        for (i = 0; i < tg; i++) {
            common_batch_clear(g_batch);
            for (j = 0; j < pl; j++) {
                common_batch_add(g_batch, 0, i, { j }, true);
            }
            if (llama_decode(this->_ctx, g_batch) != 0) {
                LOGe("llama_decode() failed during text generation");
            }
        }
        const auto t_tg_end = ggml_time_us();

        llama_memory_clear(llama_get_memory(this->_ctx), false);

        const auto t_pp = double(t_pp_end - t_pp_start) / 1000000.0;
        const auto t_tg = double(t_tg_end - t_tg_start) / 1000000.0;
        const auto speed_pp = double(pp) / t_pp;
        const auto speed_tg = double(pl * tg) / t_tg;

        pp_avg += speed_pp;
        tg_avg += speed_tg;
        pp_std += speed_pp * speed_pp;
        tg_std += speed_tg * speed_tg;
    }

    llama_batch_free(g_batch);

    pp_avg /= double(nr);
    tg_avg /= double(nr);

    if (nr > 1) {
        pp_std = sqrt(pp_std / double(nr - 1) - pp_avg * pp_avg * double(nr) / double(nr - 1));
        tg_std = sqrt(tg_std / double(nr - 1) - tg_avg * tg_avg * double(nr) / double(nr - 1));
    } else {
        pp_std = 0;
        tg_std = 0;
    }

    char model_desc[128];
    llama_model_desc(this->_model, model_desc, sizeof(model_desc));
    const auto model_size     = double(llama_model_size(this->_model)) / 1024.0 / 1024.0 / 1024.0;
    const auto model_n_params = double(llama_model_n_params(this->_model)) / 1e9;

    std::stringstream result;
    result << std::setprecision(3);
    result << "Model: " << model_desc << " | " << model_size << " GiB | " << model_n_params << "B params\n";
    result << "PP " << pp << ": " << pp_avg << " +/- " << pp_std << " t/s\n";
    result << "TG " << tg << ": " << tg_avg << " +/- " << tg_std << " t/s\n";
    return result.str();
}
