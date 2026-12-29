#include <jni.h>
#include <string>
#include <vector>
#include <cstring>
#include <android/log.h>
#include "whisper.h"

#define TAG "AsterWhisperJNI"

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_jarvis_voice_WhisperEngine_nativeInit(
    JNIEnv *env,
    jclass /*clazz*/,
    jstring modelPath
) {
    if (modelPath == nullptr) return 0;
    const char *path = env->GetStringUTFChars(modelPath, nullptr);
    if (path == nullptr) return 0;

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(modelPath, path);

    if (ctx == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "Failed to init whisper context");
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jstring JNICALL
Java_com_jarvis_voice_WhisperEngine_nativeTranscribe(
    JNIEnv *env,
    jclass /*clazz*/,
    jlong ctxPtr,
    jshortArray pcmArray,
    jint length,
    jint threads,
    jstring langStr
) {
    if (ctxPtr == 0 || pcmArray == nullptr || length <= 0) {
        return env->NewStringUTF("");
    }
    whisper_context *ctx = reinterpret_cast<whisper_context *>(ctxPtr);

    std::vector<jshort> pcm16(static_cast<size_t>(length));
    env->GetShortArrayRegion(pcmArray, 0, length, pcm16.data());

    std::vector<float> pcmf32(static_cast<size_t>(length));
    for (int i = 0; i < length; ++i) {
        pcmf32[i] = static_cast<float>(pcm16[i]) / 32768.0f;
    }

    const char *lang = langStr != nullptr ? env->GetStringUTFChars(langStr, nullptr) : "ru";

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_progress   = false;
    params.print_special    = false;
    params.print_realtime   = false;
    params.print_timestamps = false;
    params.translate        = false;
    params.no_timestamps    = true;
    params.single_segment   = true;
    params.no_context       = true;
    params.n_threads        = threads > 0 ? threads : 4;
    params.language         = lang != nullptr ? lang : "ru";
    params.suppress_blank   = true;
    params.suppress_nst     = true;
    params.temperature      = 0.0f;
    params.initial_prompt   = "Астер, Джарвис, открой приложение, найди в Ютубе, выключи экран, разблокируй экран, следующая музыка.";

    int rc = whisper_full(ctx, params, pcmf32.data(), static_cast<int>(pcmf32.size()));
    if (langStr != nullptr && lang != nullptr) {
        env->ReleaseStringUTFChars(langStr, lang);
    }

    if (rc != 0) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "whisper_full failed: %d", rc);
        return env->NewStringUTF("");
    }

    std::string out;
    int n_segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < n_segments; ++i) {
        const char *seg = whisper_full_get_segment_text(ctx, i);
        if (seg != nullptr) {
            out += seg;
        }
    }
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT void JNICALL
Java_com_jarvis_voice_WhisperEngine_nativeFree(
    JNIEnv * /*env*/,
    jclass /*clazz*/,
    jlong ctxPtr
) {
    if (ctxPtr != 0) {
        whisper_context *ctx = reinterpret_cast<whisper_context *>(ctxPtr);
        whisper_free(ctx);
    }
}

} // extern "C"
