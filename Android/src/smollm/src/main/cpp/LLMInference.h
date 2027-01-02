#ifndef LLMINFERENCE_H
#define LLMINFERENCE_H

#include "llama.h"
#include "common.h"
#include "ggml.h"
#include <string>
#include <utility>
#include <vector>

class LLMInference {
public:
    void loadModel(const char *model_path, float minP, float temperature, float topP, int topK,
                   float repeatPenalty, bool storeChats, long contextSize, int maxBatchSize,
                   int nGpuLayers, const char *chatTemplate, int nThreads, int nThreadsBatch,
                   bool useMmap, bool useMlock, bool useQ8KvCache, const char *cacheDirectory);
    void addChatMessage(const char *message, const char *role);
    void setConversationState(const char *sessionId,
                              const std::vector<std::pair<std::string, std::string>> &messages);
    float getResponseGenerationTime() const;
    float getPromptProcessingSpeed() const;
    void clearPersistentCacheForSession(const char *sessionId);
    void clearAllPersistentCache();
    int getContextSizeUsed() const;
    void startCompletion(const char *query, int maxNewTokens);
    std::string completionLoop();
    std::string completionBatch(int maxTokens);
    int getResponseTokenCount() const;
    void stopCompletion();
    std::string benchModel(int pp, int tg, int pl, int nr);
    ~LLMInference();

private:
    llama_model *_model = nullptr;
    llama_context *_ctx = nullptr;
    llama_sampler *_sampler = nullptr;
    llama_batch *_batch = nullptr;
    llama_token _currToken;

    std::vector<llama_chat_message> _messages;
    std::vector<char> _formattedMessages;
    std::vector<llama_token> _promptTokens;
    std::vector<llama_token> _kvTokens;
    std::string _response;
    std::string _cacheResponseTokens;
    // Rolling suffix detects stop markers spanning token-piece boundaries.
    std::string _stopSequenceTail;
    const char *_chatTemplate = nullptr;
    bool _storeChats = true;
    std::string _assistantRole = "assistant";

    int64_t _responseGenerationTime = 0;
    int _responseNumTokens = 0;
    int64_t _promptPrefillTime = 0;
    size_t _promptNumTokens = 0;
    int _nCtxUsed = 0;
    uint32_t _nBatch = 512;
    llama_pos _promptStartPosition = 0;
    llama_pos _nextTokenPosition = 0;
    bool _promptPrefillComplete = false;
    bool _contextLimitReached = false;
    int _maxNewTokens = 4096;
    int _generationTokenCount = 0;
    bool _generationLimitReached = false;
    std::string _pendingCompletionMarker;
    std::string _cacheDirectory;
    std::string _cacheFilePath;
    std::string _activeCacheFilePath;
    std::string _cacheIdentity;
    bool loadPersistentCache();
    void savePersistentCache();
    void prunePersistentCache();

    llama_batch g_batch;

    static bool _isValidUtf8(const char *response);
};

#endif // LLMINFERENCE_H
