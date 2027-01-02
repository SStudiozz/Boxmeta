#include "LLMInference.h"
#include <jni.h>
#include <string>
#include <utility>
#include <vector>

extern "C" JNIEXPORT jlong JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_loadModel(JNIEnv* env, jobject thiz, jstring modelPath, jfloat minP,
                                            jfloat temperature, jfloat topP, jint topK, jfloat repeatPenalty,
                                            jboolean storeChats, jlong contextSize, jint maxBatchSize,
                                            jint nGpuLayers, jstring chatTemplate, jint nThreads, jint nThreadsBatch,
                                            jboolean useMmap, jboolean useMlock, jboolean useQ8KvCache, jstring cacheDirectory) {
    jboolean    isCopy           = true;
    const char* modelPathCstr    = env->GetStringUTFChars(modelPath, &isCopy);
    auto*       llmInference     = new LLMInference();
    const char* chatTemplateCstr = env->GetStringUTFChars(chatTemplate, &isCopy);
    const char* cacheDirectoryCstr = env->GetStringUTFChars(cacheDirectory, &isCopy);

    try {
        llmInference->loadModel(modelPathCstr, minP, temperature, topP, topK, repeatPenalty,
                                storeChats, contextSize, maxBatchSize, nGpuLayers, chatTemplateCstr, nThreads,
                                nThreadsBatch, useMmap, useMlock, useQ8KvCache, cacheDirectoryCstr);
    } catch (std::exception& error) {
        env->ReleaseStringUTFChars(modelPath, modelPathCstr);
        env->ReleaseStringUTFChars(chatTemplate, chatTemplateCstr);
        env->ReleaseStringUTFChars(cacheDirectory, cacheDirectoryCstr);
        delete llmInference;
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return 0;
    }

    env->ReleaseStringUTFChars(modelPath, modelPathCstr);
    env->ReleaseStringUTFChars(chatTemplate, chatTemplateCstr);
    env->ReleaseStringUTFChars(cacheDirectory, cacheDirectoryCstr);
    return reinterpret_cast<jlong>(llmInference);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_addChatMessage(JNIEnv* env, jobject thiz, jlong modelPtr, jstring message,
                                                 jstring role) {
    jboolean    isCopy       = true;
    const char* messageCstr  = env->GetStringUTFChars(message, &isCopy);
    const char* roleCstr     = env->GetStringUTFChars(role, &isCopy);
    auto*       llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    llmInference->addChatMessage(messageCstr, roleCstr);
    env->ReleaseStringUTFChars(message, messageCstr);
    env->ReleaseStringUTFChars(role, roleCstr);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_nativeSetConversationState(
        JNIEnv* env, jobject, jlong modelPtr, jstring sessionId,
        jobjectArray roles, jobjectArray contents) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    if (llmInference == nullptr) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Model is not loaded");
        return;
    }
    const jsize roleCount = roles == nullptr ? 0 : env->GetArrayLength(roles);
    const jsize contentCount = contents == nullptr ? 0 : env->GetArrayLength(contents);
    if (roleCount != contentCount) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Chat history arrays must have equal lengths");
        return;
    }

    jboolean isCopy = JNI_FALSE;
    const char* sessionIdChars = sessionId == nullptr ? nullptr : env->GetStringUTFChars(sessionId, &isCopy);
    std::vector<std::pair<std::string, std::string>> messages;
    messages.reserve(static_cast<size_t>(roleCount));
    for (jsize i = 0; i < roleCount; ++i) {
        auto role = static_cast<jstring>(env->GetObjectArrayElement(roles, i));
        auto content = static_cast<jstring>(env->GetObjectArrayElement(contents, i));
        const char* roleChars = role == nullptr ? "" : env->GetStringUTFChars(role, &isCopy);
        const char* contentChars = content == nullptr ? "" : env->GetStringUTFChars(content, &isCopy);
        messages.emplace_back(roleChars == nullptr ? "" : roleChars,
                              contentChars == nullptr ? "" : contentChars);
        if (role != nullptr && roleChars != nullptr) env->ReleaseStringUTFChars(role, roleChars);
        if (content != nullptr && contentChars != nullptr) env->ReleaseStringUTFChars(content, contentChars);
        if (role != nullptr) env->DeleteLocalRef(role);
        if (content != nullptr) env->DeleteLocalRef(content);
    }
    try {
        llmInference->setConversationState(sessionIdChars, messages);
    } catch (const std::exception& error) {
        if (sessionId != nullptr && sessionIdChars != nullptr) env->ReleaseStringUTFChars(sessionId, sessionIdChars);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return;
    }
    if (sessionId != nullptr && sessionIdChars != nullptr) env->ReleaseStringUTFChars(sessionId, sessionIdChars);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_nativeClearPersistentCache(
        JNIEnv* env, jobject, jlong modelPtr, jstring sessionId) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    if (llmInference == nullptr || sessionId == nullptr) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Model or session is unavailable");
        return;
    }
    const char* chars = env->GetStringUTFChars(sessionId, nullptr);
    if (chars == nullptr) return;
    llmInference->clearPersistentCacheForSession(chars);
    env->ReleaseStringUTFChars(sessionId, chars);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_nativeClearAllPersistentCache(
        JNIEnv* env, jobject, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    if (llmInference == nullptr) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Model is not loaded");
        return;
    }
    llmInference->clearAllPersistentCache();
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_getResponseGenerationSpeed(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    return llmInference->getResponseGenerationTime();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_getResponseTokenCount(
        JNIEnv*, jobject, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    return llmInference == nullptr ? 0 : llmInference->getResponseTokenCount();
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_getPromptProcessingSpeed(
        JNIEnv*, jobject, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    return llmInference == nullptr ? 0.0f : llmInference->getPromptProcessingSpeed();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_getContextSizeUsed(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    return llmInference->getContextSizeUsed();
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_close(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    delete llmInference;
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_startCompletion(
        JNIEnv* env, jobject thiz, jlong modelPtr, jstring prompt, jint maxNewTokens) {
    jboolean    isCopy       = true;
    const char* promptCstr   = env->GetStringUTFChars(prompt, &isCopy);
    auto*       llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    try {
        llmInference->startCompletion(promptCstr, static_cast<int>(maxNewTokens));
    } catch (std::exception& error) {
        env->ReleaseStringUTFChars(prompt, promptCstr);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return;
    }
    env->ReleaseStringUTFChars(prompt, promptCstr);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_completionBatch(
        JNIEnv* env, jobject, jlong modelPtr, jint maxTokens) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    try {
        std::string response = llmInference->completionBatch(static_cast<int>(maxTokens));
        return env->NewStringUTF(response.c_str());
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_completionLoop(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    try {
        std::string response = llmInference->completionLoop();
        return env->NewStringUTF(response.c_str());
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_stopCompletion(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    llmInference->stopCompletion();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_benchModel(JNIEnv* env, jobject /*unused*/, jlong modelPtr, jint pp, jint tg, jint pl,
                                             jint nr) {
    auto*       llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    std::string result       = llmInference->benchModel(pp, tg, pl, nr);
    return env->NewStringUTF(result.c_str());
}
