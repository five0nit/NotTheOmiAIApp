#include <jni.h>
#include <whisper.h>
#include "whisper_safety.h"
#include <algorithm>
#include <atomic>
#include <limits>
#include <memory>
#include <mutex>
#include <unordered_map>

namespace {
using nottheomi::Wiped;
struct Engine {
    whisper_context *ctx = nullptr;
    std::atomic<bool> cancelled{false};
    std::mutex inference;
    ~Engine() { if (ctx) whisper_free(ctx); }
};
// Opaque monotonically allocated IDs are not raw pointers. Invalid/stale handles
// cannot dereference arbitrary memory; cancellation and close retain ownership.
std::mutex registry_mutex;
std::unordered_map<jlong, std::shared_ptr<Engine>> registry;
jlong next_handle = 1;
std::once_flag quiet_once;
void quiet(ggml_log_level, const char *, void *) {} // No paths/audio/transcripts.

void fail(JNIEnv *env, const char *message) noexcept {
    if (env->ExceptionCheck()) return; // Preserve JVM allocation/array exceptions.
    jclass exception = env->FindClass("java/io/IOException");
    if (exception) {
        env->ThrowNew(exception, message);
        env->DeleteLocalRef(exception);
    }
}
std::shared_ptr<Engine> lookup(jlong handle) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    const auto entry = registry.find(handle);
    return entry == registry.end() ? nullptr : entry->second;
}
bool cancelled(void *data) {
    return static_cast<Engine *>(data)->cancelled.load(std::memory_order_acquire);
}
bool begin_encoder(whisper_context *, whisper_state *, void *data) {
    return !cancelled(data);
}
jstring empty(JNIEnv *env) { return env->NewString(nullptr, 0); }

jlong open_file(JNIEnv *env, jstring name) {
    if (!name) { fail(env, "Missing Whisper model path"); return 0; }
    const jsize size = env->GetStringLength(name);
    if (size == 0 || size > 4096) { fail(env, "Invalid Whisper model path"); return 0; }
    Wiped<std::vector<uint16_t>> chars;
    chars.value.resize(size);
    env->GetStringRegion(name, 0, size, reinterpret_cast<jchar *>(chars.value.data()));
    if (env->ExceptionCheck()) return 0;
    Wiped<std::string> path;
    path.value = nottheomi::path_utf8(chars.value.data(), chars.value.size());
    std::call_once(quiet_once, [] { whisper_log_set(quiet, nullptr); ggml_log_set(quiet, nullptr); });
    auto state = std::make_shared<Engine>();
    auto options = whisper_context_default_params();
    options.use_gpu = false;
    options.flash_attn = false;
    state->ctx = whisper_init_from_file_with_params(path.value.c_str(), options);
    if (!state->ctx) { fail(env, "Whisper model initialization failed"); return 0; }
    std::lock_guard<std::mutex> lock(registry_mutex);
    if (next_handle == std::numeric_limits<jlong>::max()) {
        fail(env, "Whisper handle capacity exceeded"); return 0;
    }
    const jlong handle = next_handle++;
    registry.emplace(handle, std::move(state));
    return handle;
}

// Build Java values directly: no JSON codec/dependency and no modified-UTF-8 loss.
// JNI local references for each fragment are deleted before the next iteration.
jobject timed_transcript(JNIEnv *env, Engine *state, int samples) {
    const int segments = state ? whisper_full_n_segments(state->ctx) : 0;
    constexpr int max_segments = 4096; // TimedTranscript.MAX_SEGMENTS
    if (segments < 0 || segments > max_segments) {
        fail(env, "Whisper segment count exceeds output limit"); return nullptr;
    }
    jclass list_class = env->FindClass("java/util/ArrayList");
    if (!list_class) return nullptr;
    jmethodID list_ctor = env->GetMethodID(list_class, "<init>", "(I)V");
    if (!list_ctor) return nullptr;
    jmethodID add = env->GetMethodID(list_class, "add", "(Ljava/lang/Object;)Z");
    if (!add) return nullptr;
    jclass segment_class = env->FindClass("app/nottheomi/ai/TimedTranscript$Segment");
    if (!segment_class) return nullptr;
    jmethodID segment_ctor = env->GetMethodID(segment_class, "<init>", "(JJLjava/lang/String;)V");
    if (!segment_ctor) return nullptr;
    jclass transcript_class = env->FindClass("app/nottheomi/ai/TimedTranscript");
    if (!transcript_class) return nullptr;
    jmethodID transcript_ctor = env->GetMethodID(transcript_class, "<init>", "(Ljava/util/List;)V");
    if (!transcript_ctor) return nullptr;
    jobject list = env->NewObject(list_class, list_ctor, segments);
    if (!list || env->ExceptionCheck()) return nullptr;
    const int64_t duration_ms = (samples + 15LL) / 16;
    int64_t previous_start = -1;
    size_t text_bytes = 0;
    for (int i = 0; i < segments; ++i) {
        if (cancelled(state)) break;
        if (!(whisper_full_get_segment_no_speech_prob(state->ctx, i) < 0.6f)) continue;
        const int64_t start = whisper_full_get_segment_t0(state->ctx, i);
        const int64_t end = whisper_full_get_segment_t1(state->ctx, i);
        // Whisper units are 10ms. Validate before multiplying, never manufacture
        // evenly distributed times or accept a malformed/inverted native result.
        if (start < 0 || start < previous_start || end < start || end > 3000) {
            fail(env, "Invalid Whisper segment timing"); return nullptr;
        }
        previous_start = start;
        if (start * 10 >= duration_ms) continue; // Exclude sub-second padding.
        const char *part = whisper_full_get_segment_text(state->ctx, i);
        if (!part) { fail(env, "Invalid Whisper text result"); return nullptr; }
        const size_t remaining = nottheomi::kMaxTextBytes - text_bytes;
        size_t length = 0;
        while (length <= remaining && part[length] != '\0') ++length;
        if (length > remaining) { fail(env, "Whisper text exceeds output limit"); return nullptr; }
        text_bytes += length;
        if (length == 0) continue;
        Wiped<std::vector<uint16_t>> utf16;
        utf16.value = nottheomi::text_utf16(std::string_view(part, length));
        jstring text = env->NewString(reinterpret_cast<const jchar *>(utf16.value.data()),
                                     static_cast<jsize>(utf16.value.size()));
        if (!text || env->ExceptionCheck()) return nullptr;
        jobject segment = env->NewObject(segment_class, segment_ctor,
                static_cast<jlong>(start * 10), static_cast<jlong>(std::min(end * 10, duration_ms)), text);
        env->DeleteLocalRef(text);
        if (!segment || env->ExceptionCheck()) return nullptr;
        env->CallBooleanMethod(list, add, segment);
        env->DeleteLocalRef(segment);
        if (env->ExceptionCheck()) return nullptr;
    }
    if (state && cancelled(state)) {
        env->DeleteLocalRef(list);
        env->DeleteLocalRef(list_class);
        env->DeleteLocalRef(segment_class);
        env->DeleteLocalRef(transcript_class);
        return timed_transcript(env, nullptr, 0); // Never expose a cancelled partial.
    }
    return env->NewObject(transcript_class, transcript_ctor, list);
}

jobject empty_result(JNIEnv *env, bool timed) {
    return timed ? timed_transcript(env, nullptr, 0) : empty(env);
}

jobject transcribe(JNIEnv *env, jlong handle, jshortArray samples, jint threads, bool timed) {
    auto state = lookup(handle);
    if (!state || !samples) { fail(env, "Invalid Whisper input boundary"); return nullptr; }
    const jsize count = env->GetArrayLength(samples);
    if (env->ExceptionCheck()) return nullptr;
    if (count > nottheomi::kMaxSamples) {
        fail(env, "Whisper input exceeds 30 seconds"); return nullptr;
    }
    std::lock_guard<std::mutex> lock(state->inference);
    if (cancelled(state.get()) || count == 0) return empty_result(env, timed);
    // Never pin a Java array across inference. Caller retains and wipes its own
    // short[]; all native raw PCM copies are overwritten on every exit path.
    Wiped<std::vector<jshort>> pcm;
    Wiped<std::vector<float>> audio;
    pcm.value.resize(count);
    audio.value.resize(std::max<int>(count, nottheomi::kSampleRate), 0.0f);
    env->GetShortArrayRegion(samples, 0, count, pcm.value.data());
    if (env->ExceptionCheck()) return nullptr;
    double energy = 0;
    for (jsize i = 0; i < count; ++i) {
        const float value = pcm.value[i] / 32768.0f;
        audio.value[i] = value;
        energy += static_cast<double>(value) * value;
    }
    nottheomi::wipe(pcm.value);
    // 100ms minimum and RMS floor suppress digital silence/near-zero noise.
    // Not a claim that silence filtering eliminates all model hallucinations.
    if (count < 1600 || energy / count < 0.00000064 || cancelled(state.get())) return empty_result(env, timed);
    auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads = std::clamp<int>(threads, 1, 4);
    p.language = "en";
    p.detect_language = false;
    p.translate = false;
    p.no_context = true;
    p.n_max_text_ctx = 0;
    p.no_timestamps = !timed;
    // Upstream computes token alignment and wraps at word boundaries. A word
    // may contain several tokens; keep those together instead of guessing spans
    // in Java or splitting arbitrary UTF-8 bytes. Ordinary decoding is unchanged.
    p.token_timestamps = timed;
    p.max_len = timed ? 1 : 0;
    p.split_on_word = timed;
    p.single_segment = false;
    p.print_realtime = p.print_progress = p.print_timestamps = p.print_special = false;
    p.debug_mode = false;
    p.suppress_blank = true;
    p.suppress_nst = true;
    p.temperature = p.temperature_inc = 0.0f;
    p.greedy.best_of = 1;
    p.no_speech_thold = 0.6f;
    p.logprob_thold = -1.0f;
    p.entropy_thold = 2.4f;
    // Full model audio context (not experimental shortened-context decoding).
    p.audio_ctx = 0;
    p.vad = false; // No secondary model, model download or network path.
    p.abort_callback = cancelled;
    p.abort_callback_user_data = state.get();
    p.encoder_begin_callback = begin_encoder;
    p.encoder_begin_callback_user_data = state.get();
    const int result = whisper_full(state->ctx, p, audio.value.data(),
                                   static_cast<int>(audio.value.size()));
    nottheomi::wipe(audio.value);
    if (cancelled(state.get())) return empty_result(env, timed); // Never publish a cancelled partial.
    if (result != 0) { fail(env, "Whisper inference failed"); return nullptr; }
    if (timed) return timed_transcript(env, state.get(), count);
    Wiped<std::string> text;
    const int segments = whisper_full_n_segments(state->ctx);
    for (int i = 0; i < segments; ++i) {
        // Comparison also excludes NaN probabilities.
        if (!(whisper_full_get_segment_no_speech_prob(state->ctx, i) < 0.6f)) continue;
        const char *part = whisper_full_get_segment_text(state->ctx, i);
        if (!part) { fail(env, "Invalid Whisper text result"); return nullptr; }
        const size_t remaining = nottheomi::kMaxTextBytes - text.value.size();
        size_t length = 0;
        while (length <= remaining && part[length] != '\0') ++length;
        if (length > remaining) { fail(env, "Whisper text exceeds output limit"); return nullptr; }
        text.value.append(part, length);
    }
    if (cancelled(state.get())) return empty_result(env, timed);
    Wiped<std::vector<uint16_t>> utf16;
    utf16.value = nottheomi::text_utf16(text.value);
    return env->NewString(reinterpret_cast<const jchar *>(utf16.value.data()),
                          static_cast<jsize>(utf16.value.size()));
}
} // namespace

// C++ exceptions must never unwind into the JVM. Errors deliberately contain no
// model paths, transcripts, audio or implementation exception messages.
extern "C" JNIEXPORT jlong JNICALL
Java_app_nottheomi_ai_WhisperNative_openFile(JNIEnv *env, jclass, jstring name) {
    try { return open_file(env, name); }
    catch (const std::bad_alloc &) { fail(env, "Whisper memory allocation failed"); }
    catch (...) { fail(env, "Whisper model initialization failed"); }
    return 0;
}
extern "C" JNIEXPORT jstring JNICALL
Java_app_nottheomi_ai_WhisperNative_transcribe(JNIEnv *env, jclass, jlong handle,
                                            jshortArray samples, jint threads) {
    try { return static_cast<jstring>(transcribe(env, handle, samples, threads, false)); }
    catch (const std::bad_alloc &) { fail(env, "Whisper memory allocation failed"); }
    catch (...) { fail(env, "Whisper inference failed"); }
    return nullptr;
}
extern "C" JNIEXPORT jobject JNICALL
Java_app_nottheomi_ai_WhisperNative_transcribeTimed(JNIEnv *env, jclass, jlong handle,
                                                 jshortArray samples, jint threads) {
    try { return transcribe(env, handle, samples, threads, true); }
    catch (const std::bad_alloc &) { fail(env, "Whisper memory allocation failed"); }
    catch (...) { fail(env, "Whisper inference failed"); }
    return nullptr;
}
extern "C" JNIEXPORT void JNICALL
Java_app_nottheomi_ai_WhisperNative_cancel(JNIEnv *env, jclass, jlong handle) {
    try { if (auto state = lookup(handle)) state->cancelled.store(true, std::memory_order_release); }
    catch (...) { fail(env, "Whisper cancellation failed"); }
}
extern "C" JNIEXPORT void JNICALL
Java_app_nottheomi_ai_WhisperNative_close(JNIEnv *env, jclass, jlong handle) {
    try {
        std::shared_ptr<Engine> state;
        {
            std::lock_guard<std::mutex> lock(registry_mutex);
            const auto entry = registry.find(handle);
            if (entry == registry.end()) return; // Idempotent close, including zero.
            state = entry->second;
            state->cancelled.store(true, std::memory_order_release);
            registry.erase(entry);
        }
        // Current inference owns a shared reference, so even a close/cancel race
        // cannot free its context underneath it. Wait for the active call.
        std::lock_guard<std::mutex> lock(state->inference);
    } catch (...) { fail(env, "Whisper close failed"); }
}
