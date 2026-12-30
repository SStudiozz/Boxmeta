#include <jni.h>

#include <algorithm>
#include <atomic>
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
using executorch::extension::llm::TextLLMRunner;

struct MobileMoEHandle {
    std::unique_ptr<TextLLMRunner> runner;
    std::atomic<bool> stopRequested{false};
};

std::string fromJava(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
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

extern "C" JNIEXPORT jboolean JNICALL
Java_com_google_ai_edge_gallery_runtime_MobileMoEBridge_nativeGenerate(
    JNIEnv* env, jobject, jlong pointer, jstring prompt, jint maxNewTokens,
    jfloat temperature, jobject callback) {
    MobileMoEHandle* handle = getHandle(env, pointer);
    if (handle == nullptr) return -1;
    handle->stopRequested.store(false);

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
        config.temperature = std::clamp(static_cast<float>(temperature), 0.0f, 2.0f);

        const auto error = handle->runner->generate(
            input, config,
            [env, callback, onToken](const std::string& piece) {
                if (piece.empty() || env->ExceptionCheck()) return;
                jstring javaPiece = env->NewStringUTF(piece.c_str());
                if (javaPiece != nullptr) {
                    env->CallVoidMethod(callback, onToken, javaPiece);
                    env->DeleteLocalRef(javaPiece);
                }
            });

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
