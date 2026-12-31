#include <jni.h>
#include <cstdint>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <android/log.h>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include <executorch/examples/models/llama/runner/runner.h>
#include <executorch/extension/llm/runner/irunner.h>
#include <executorch/extension/llm/runner/text_llm_runner.h>
#include <executorch/extension/threadpool/threadpool.h>

namespace {

using executorch::extension::llm::GenerationConfig;
using executorch::extension::llm::Stats;
using executorch::extension::llm::TextLLMRunner;
using executorch::extension::llm::stats_to_json_string;

struct MobileMoEHandle {
    std::unique_ptr<TextLLMRunner> runner;
    std::atomic<bool> stopRequested{false};
};

std::string encodeUtf8(uint32_t codePoint) {
    std::string result;
    if (codePoint <= 0x7f) {
        result.push_back(static_cast<char>(codePoint));
    } else if (codePoint <= 0x7ff) {
        result.push_back(static_cast<char>(0xc0 | (codePoint >> 6)));
        result.push_back(static_cast<char>(0x80 | (codePoint & 0x3f)));
    } else if (codePoint <= 0xffff) {
        result.push_back(static_cast<char>(0xe0 | (codePoint >> 12)));
        result.push_back(static_cast<char>(0x80 | ((codePoint >> 6) & 0x3f)));
        result.push_back(static_cast<char>(0x80 | (codePoint & 0x3f)));
    } else {
        result.push_back(static_cast<char>(0xf0 | (codePoint >> 18)));
        result.push_back(static_cast<char>(0x80 | ((codePoint >> 12) & 0x3f)));
        result.push_back(static_cast<char>(0x80 | ((codePoint >> 6) & 0x3f)));
        result.push_back(static_cast<char>(0x80 | (codePoint & 0x3f)));
    }
    return result;
}

std::string fromJava(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const jsize length = env->GetStringLength(value);
    const jchar* chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) return {};

    std::string result;
    result.reserve(static_cast<size_t>(length) * 3);
    for (jsize i = 0; i < length; ++i) {
        uint32_t codePoint = chars[i];
        if (codePoint >= 0xd800 && codePoint <= 0xdbff) {
            if (i + 1 < length && chars[i + 1] >= 0xdc00 && chars[i + 1] <= 0xdfff) {
                codePoint = 0x10000 +
                    ((codePoint - 0xd800) << 10) + (chars[++i] - 0xdc00);
            } else {
                codePoint = 0xfffd;
            }
        } else if (codePoint >= 0xdc00 && codePoint <= 0xdfff) {
            codePoint = 0xfffd;
        }
        result += encodeUtf8(codePoint);
    }
    env->ReleaseStringChars(value, chars);
    return result;
}

jstring toJava(JNIEnv* env, const std::string& value) {
    std::u16string utf16;
    utf16.reserve(value.size());
    for (size_t i = 0; i < value.size();) {
        const uint8_t lead = static_cast<uint8_t>(value[i]);
        uint32_t codePoint = 0xfffd;
        size_t count = 1;
        if (lead <= 0x7f) {
            codePoint = lead;
        } else if ((lead & 0xe0) == 0xc0) {
            codePoint = lead & 0x1f;
            count = 2;
        } else if ((lead & 0xf0) == 0xe0) {
            codePoint = lead & 0x0f;
            count = 3;
        } else if ((lead & 0xf8) == 0xf0) {
            codePoint = lead & 0x07;
            count = 4;
        }

        bool valid = i + count <= value.size();
        if (valid && count > 1) {
            for (size_t j = 1; j < count; ++j) {
                const uint8_t next = static_cast<uint8_t>(value[i + j]);
                if ((next & 0xc0) != 0x80) {
                    valid = false;
                    break;
                }
                codePoint = (codePoint << 6) | (next & 0x3f);
            }
            if ((count == 2 && codePoint < 0x80) ||
                (count == 3 && codePoint < 0x800) ||
                (count == 4 && codePoint < 0x10000) ||
                codePoint > 0x10ffff ||
                (codePoint >= 0xd800 && codePoint <= 0xdfff)) {
                valid = false;
            }
        }
        if (!valid) {
            codePoint = 0xfffd;
            count = 1;
        }
        i += count;
        if (codePoint <= 0xffff) {
            utf16.push_back(static_cast<char16_t>(codePoint));
        } else {
            codePoint -= 0x10000;
            utf16.push_back(static_cast<char16_t>(0xd800 + (codePoint >> 10)));
            utf16.push_back(static_cast<char16_t>(0xdc00 + (codePoint & 0x3ff)));
        }
    }
    return env->NewString(
        reinterpret_cast<const jchar*>(utf16.data()),
        static_cast<jsize>(utf16.size()));
}

// Return the longest prefix that does not end halfway through a UTF-8 code point.
size_t completeUtf8PrefixLength(const std::string& value) {
    if (value.empty()) return 0;
    size_t leadIndex = value.size() - 1;
    while (leadIndex > 0 &&
           (static_cast<uint8_t>(value[leadIndex]) & 0xc0) == 0x80) {
        --leadIndex;
    }
    const uint8_t lead = static_cast<uint8_t>(value[leadIndex]);
    size_t expected = 1;
    if ((lead & 0xe0) == 0xc0) expected = 2;
    else if ((lead & 0xf0) == 0xe0) expected = 3;
    else if ((lead & 0xf8) == 0xf0) expected = 4;
    const size_t available = value.size() - leadIndex;
    return expected > available ? leadIndex : value.size();
}

void throwJava(JNIEnv* env, const std::string& message) {
    jclass exceptionClass = env->FindClass("java/lang/IllegalStateException");
    if (exceptionClass != nullptr) {
        env->ThrowNew(exceptionClass, message.c_str());
    }
}

MobileMoEHandle* getHandle(JNIEnv* env, jlong pointer) {
    auto* handle = reinterpret_cast<MobileMoEHandle*>(pointer);
    if (handle == nullptr || !handle->runner) {
        throwJava(env, "MobileMoE runtime is not initialized");
        return nullptr;
    }
    return handle;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_google_ai_edge_gallery_runtime_MobileMoEBridge_nativeCreate(
    JNIEnv* env, jobject, jstring modelPath, jstring tokenizerDirectory, jint cpuThreads) {
    try {
        const std::string model = fromJava(env, modelPath);
        const std::string tokenizer = fromJava(env, tokenizerDirectory);
        if (model.empty() || tokenizer.empty()) {
            throw std::runtime_error("Model path and tokenizer directory are required");
        }

        const int threads = std::clamp(static_cast<int>(cpuThreads), 1, 8);
        executorch::extension::threadpool::get_threadpool()
            ->_unsafe_reset_threadpool(static_cast<uint32_t>(threads));

        auto handle = std::make_unique<MobileMoEHandle>();
        handle->runner = example::create_llama_runner(
            model, tokenizer, std::vector<std::string>{}, -1.0f);
        if (!handle->runner) {
            throw std::runtime_error(
                "ExecuTorch could not load the Hugging Face tokenizer. Check tokenizer.json and tokenizer_config.json.");
        }

        const auto loadError = handle->runner->load();
        if (loadError != executorch::runtime::Error::Ok) {
            throw std::runtime_error(
                "ExecuTorch failed to load model.pte (error " +
                std::to_string(static_cast<int>(loadError)) + ")");
        }
        return reinterpret_cast<jlong>(handle.release());
    } catch (const std::exception& error) {
        throwJava(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_google_ai_edge_gallery_runtime_MobileMoEBridge_nativeGenerate(
    JNIEnv* env, jobject, jlong pointer, jstring prompt, jint maxNewTokens,
    jfloat temperature, jobject callback) {
    MobileMoEHandle* handle = getHandle(env, pointer);
    if (handle == nullptr) return -1;
    if (handle->stopRequested.exchange(false)) {
        handle->runner->reset();
        return 1;
    }

    bool eosObserved = false;
    std::string eosWindow;
    uint64_t generatedTokenCount = 0;

    try {
        const std::string input = fromJava(env, prompt);
        if (input.empty()) {
            throw std::runtime_error("Prompt cannot be empty");
        }
        if (maxNewTokens < 1 || maxNewTokens > 4096) {
            throw std::runtime_error("Maximum new tokens must be between 1 and 4096");
        }

        jclass callbackClass = env->GetObjectClass(callback);
        jmethodID onToken = callbackClass == nullptr ? nullptr :
            env->GetMethodID(callbackClass, "onToken", "(Ljava/lang/String;)V");
        if (onToken == nullptr) {
            throw std::runtime_error("Token callback is missing onToken(String)");
        }

        GenerationConfig config{};
        config.echo = false;
        config.max_new_tokens = maxNewTokens;
        config.temperature = std::clamp(static_cast<float>(temperature), 0.0f, 1.0f);

        // Coalesce pieces into fewer JNI crossings, with a 33 ms flush ceiling.
        std::string pendingPiece;
        size_t pendingPieceCount = 0;
        auto lastCallbackFlush = std::chrono::steady_clock::now();
        auto flushPending = [&](bool finalFlush) {
            if (pendingPiece.empty() || env->ExceptionCheck()) return;
            const size_t safeLength = finalFlush
                ? pendingPiece.size()
                : completeUtf8PrefixLength(pendingPiece);
            if (safeLength == 0) return;
            const std::string ready = pendingPiece.substr(0, safeLength);
            jstring javaPiece = toJava(env, ready);
            if (javaPiece != nullptr) {
                env->CallVoidMethod(callback, onToken, javaPiece);
                env->DeleteLocalRef(javaPiece);
            }
            pendingPiece.erase(0, safeLength);
            pendingPieceCount = pendingPiece.empty() ? 0 : 1;
            lastCallbackFlush = std::chrono::steady_clock::now();
        };

        const auto error = handle->runner->generate(
            input, config,
            [&](const std::string& piece) {
                if (env->ExceptionCheck()) return;
                // TextTokenGenerator clears its internal stop flag when the decode loop starts.
                // Re-apply stop requests here, including those arriving during prompt prefill.
                if (handle->stopRequested.load()) {
                    handle->runner->stop();
                    return;
                }
                static const std::vector<std::string> endMarkers = {
                    "<|eot|>", "<|eot_id|>", "<|end_of_turn|>", "<|im_end|>",
                    "<|endoftext|>", "<|eos|>", "<|eos_token|>", "</s>"
                };
                eosWindow += piece;
                constexpr size_t longestEndMarker = 16;
                if (eosWindow.size() > longestEndMarker) {
                    eosWindow.erase(0, eosWindow.size() - longestEndMarker);
                }
                for (const auto& marker : endMarkers) {
                    if (eosWindow.find(marker) != std::string::npos) {
                        eosObserved = true;
                        break;
                    }
                }
                if (piece.empty()) return;
                pendingPiece += piece;
                ++pendingPieceCount;
                const auto now = std::chrono::steady_clock::now();
                if (pendingPieceCount >= 4 ||
                    now - lastCallbackFlush >= std::chrono::milliseconds(33)) {
                    flushPending(false);
                }
            },
            [&generatedTokenCount](const Stats& stats) {
                generatedTokenCount = static_cast<uint64_t>(std::max<int64_t>(0, stats.num_generated_tokens));
                const std::string summary = stats_to_json_string(stats);
                __android_log_print(ANDROID_LOG_INFO, "BoxMobileMoE",
                                    "PTE inference metrics: %s", summary.c_str());
            });

        flushPending(true);
        if (env->ExceptionCheck()) return -1;
        if (handle->stopRequested.exchange(false)) {
            // A stopped turn may have only partially advanced the KV cache.
            // Reset it so the next request starts from a clean BOS prompt.
            handle->runner->reset();
            return 1;
        }
        if (error != executorch::runtime::Error::Ok) {
            throw std::runtime_error(
                "MobileMoE generation failed (ExecuTorch error " +
                std::to_string(static_cast<int>(error)) + ")");
        }
        // TextLLMRunner emits its first token from prefill separately; Stats counts only
        // the subsequent decode loop (max_new_tokens - 1).
        const uint64_t decodeBudget = static_cast<uint64_t>(std::max(0, maxNewTokens - 1));
        if (generatedTokenCount >= decodeBudget && !eosObserved) {
            __android_log_print(ANDROID_LOG_INFO, "BoxMobileMoE",
                                "Output limit reached (%llu decode tokens); continuation available",
                                static_cast<unsigned long long>(generatedTokenCount));
            return 2;
        }
        return 0;
    } catch (const std::exception& error) {
        throwJava(env, error.what());
        return -1;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_google_ai_edge_gallery_runtime_MobileMoEBridge_nativeStop(
    JNIEnv* env, jobject, jlong pointer) {
    MobileMoEHandle* handle = getHandle(env, pointer);
    if (handle != nullptr) {
        handle->stopRequested.store(true);
        handle->runner->stop();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_google_ai_edge_gallery_runtime_MobileMoEBridge_nativeReset(
    JNIEnv* env, jobject, jlong pointer) {
    MobileMoEHandle* handle = getHandle(env, pointer);
    if (handle != nullptr) {
        handle->stopRequested.store(false);
        handle->runner->reset();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_google_ai_edge_gallery_runtime_MobileMoEBridge_nativeClose(
    JNIEnv*, jobject, jlong pointer) {
    delete reinterpret_cast<MobileMoEHandle*>(pointer);
}
