#include <android/asset_manager_jni.h>
#include <jni.h>
#include <algorithm>
#include <atomic>
#include <memory>
#include <string>
#include <vector>
#include "whisper.h"

namespace {
// Kotlin serializes decodes. ggml worker threads never call back into Java.
std::atomic<jlong> cancelled{0};
bool aborted(void * id) {
    return cancelled.load(std::memory_order_relaxed) == *static_cast<jlong *>(id);
}
struct Audio {
    std::vector<float> data;
    ~Audio() { std::fill(data.begin(), data.end(), 0.f); }
};
}

extern "C" JNIEXPORT void JNICALL
Java_tv_orbit_shield_AgentWhisper_cancel(JNIEnv *, jobject, jlong id) {
    cancelled.store(id, std::memory_order_relaxed);
}

// Return UTF-8 bytes, not JNI Modified UTF-8. Null = engine unavailable,
// zero bytes = no usable speech. Neither PCM nor transcripts go to disk.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_tv_orbit_shield_AgentWhisper_decode(JNIEnv * env, jobject, jobject assets,
                                        jfloatArray samples, jstring locale, jlong id) {
    try {
        const auto count = env->GetArrayLength(samples);
        if (count < 1 || count > 12 * WHISPER_SAMPLE_RATE || aborted(&id)) return nullptr;
        auto manager = AAssetManager_fromJava(env, assets);
        if (!manager) return nullptr;
        std::unique_ptr<AAsset, decltype(&AAsset_close)> model(
            AAssetManager_open(manager, "voice/tiny.bin", AASSET_MODE_BUFFER), AAsset_close);
        if (!model || AAsset_getLength64(model.get()) != 32152673) return nullptr;
        auto bytes = AAsset_getBuffer(model.get());
        if (!bytes) return nullptr;
        whisper_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
        auto init = whisper_context_default_params();
        init.use_gpu = false;
        std::unique_ptr<whisper_context, decltype(&whisper_free)> ctx(
            whisper_init_from_buffer_with_params(const_cast<void *>(bytes),
                AAsset_getLength64(model.get()), init), whisper_free);
        if (!ctx || aborted(&id)) return nullptr;
        Audio audio{std::vector<float>(count)};
        env->GetFloatArrayRegion(samples, 0, count, audio.data.data());
        if (env->ExceptionCheck()) return nullptr;
        const char * tag = env->GetStringUTFChars(locale, nullptr);
        if (!tag) return nullptr;
        const int lang = whisper_lang_id(tag);
        env->ReleaseStringUTFChars(locale, tag);
        auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        p.language = lang >= 0 ? whisper_lang_str(lang) : "auto";
        p.n_threads = 3;
        p.no_context = true;
        p.no_timestamps = true;
        p.print_special = p.print_progress = p.print_realtime = p.print_timestamps = false;
        p.temperature_inc = 0.f;
        p.greedy.best_of = 1;
        p.suppress_nst = true;
        p.abort_callback = aborted;
        p.abort_callback_user_data = &id;
        if (whisper_full(ctx.get(), p, audio.data.data(), count) != 0 || aborted(&id)) return nullptr;
        std::string text;
        for (int i = 0; i < whisper_full_n_segments(ctx.get()); ++i) {
            text += whisper_full_get_segment_text(ctx.get(), i);
            if (text.size() > 4800) return env->NewByteArray(0);
        }
        auto result = env->NewByteArray(static_cast<jsize>(text.size()));
        if (result && !text.empty()) env->SetByteArrayRegion(result, 0, static_cast<jsize>(text.size()),
            reinterpret_cast<const jbyte *>(text.data()));
        return result;
    } catch (...) {
        return nullptr;
    }
}
