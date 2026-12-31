// JNI glue for tinyasr (replaces whisper_jni.cpp). Same Java signatures as before:
// WhisperNative.transcribeNative(model, pcm, offset, count, language, threads, cancelled) / warmupNative(model).
// The vad model is read from silero_vad.onnx next to the .tzf model file.
#include <jni.h>

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <sched.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_WARN, "tinyasr", __VA_ARGS__)
#else
#define LOGI(...)
#endif

#include "tinyasr.h"

namespace {

struct CancelContext {
    JNIEnv * env;
    jobject cancelled;
    jmethodID get;
    std::chrono::steady_clock::time_point deadline;
};

struct ModelContext {
    std::string path;
    tinyasr_models * models = nullptr;
};

std::mutex g_mutex;
ModelContext g_model;

// Pins the calling thread to the fastest cluster and returns its core count (0: unknown, nothing pinned). tinyasr
// splits each step over all its threads, so a step waits for the little cores unless they are excluded.
int pin_to_big_cores() {
    cpu_set_t set;
    CPU_ZERO(&set);
    int cap[CPU_SETSIZE];
    int n = 0;
    int max = 0;
    for (; n < CPU_SETSIZE; ++n) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE * f = fopen(path, "r");
        if (f == nullptr) {
            break;
        }
        if (fscanf(f, "%d", &cap[n]) != 1) {
            cap[n] = 0;
        }
        fclose(f);
        if (cap[n] > max) {
            max = cap[n];
        }
    }
    int big = 0;
    for (int i = 0; i < n; ++i) {
        if (max > 0 && cap[i] * 10 >= max * 9) {
            CPU_SET(i, &set);
            ++big;
        }
    }
    if (big < 2 || sched_setaffinity(0, sizeof set, &set) != 0) {
        return 0;
    }
    return big;
}

const char * const VAD_NAME = "silero_vad.onnx";

const char * const CODING_PROMPT =
    "Transkripsi bahasa Indonesia dan istilah coding: git commit push pull merge rebase branch docker build run API JSON YAML SQL database Redis PostgreSQL MongoDB cache queue Kubernetes deploy server endpoint token JWT OAuth CORS frontend backend debug log error lint test refactor code review bug feature package library framework import export function method class variable string integer boolean array async await memory config environment CLI terminal bash script pipeline GitHub Actions React Node npm TypeScript JavaScript Python Java Kotlin Gradle Android Swift Go Rust HTML CSS Tailwind Jest Playwright Claude OpenAI LLM prompt embedding AI model fine-tune RAG agent MCP";

std::string jstring_to_utf8(JNIEnv * env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

bool is_cancelled(void * user_data) {
    auto * cancel = static_cast<CancelContext *>(user_data);
    if (cancel == nullptr) {
        return false;
    }
    if (std::chrono::steady_clock::now() > cancel->deadline) {
        return true;
    }
    if (cancel->env == nullptr || cancel->cancelled == nullptr || cancel->get == nullptr) {
        return false;
    }
    return cancel->env->CallBooleanMethod(cancel->cancelled, cancel->get) == JNI_TRUE;
}

std::string trim(const std::string & input) {
    const char * whitespace = " \t\n\r\f\v";
    const size_t first = input.find_first_not_of(whitespace);
    if (first == std::string::npos) {
        return {};
    }
    const size_t last = input.find_last_not_of(whitespace);
    return input.substr(first, last - first + 1);
}

std::vector<float> trim_silence(const std::vector<int16_t> & samples) {
    const size_t n = samples.size();
    if (n == 0) {
        return {};
    }
    const size_t win = 320; // 20 ms at 16 kHz
    const size_t nwin = (n + win - 1) / win;
    std::vector<float> rms(nwin, 0.0f);
    float peak = 0.0f;
    for (size_t w = 0; w < nwin; ++w) {
        const size_t start = w * win;
        const size_t end = std::min(n, start + win);
        double sum = 0.0;
        for (size_t i = start; i < end; ++i) {
            const double v = static_cast<double>(samples[i]) / 32768.0;
            sum += v * v;
        }
        const float r = static_cast<float>(std::sqrt(sum / std::max<size_t>(1, end - start)));
        rms[w] = r;
        if (r > peak) {
            peak = r;
        }
    }
    if (peak < 0.0015f) {
        return {};
    }
    const float threshold = std::max(0.002f, peak * 0.04f);
    size_t first = nwin;
    size_t last = 0;
    for (size_t w = 0; w < nwin; ++w) {
        if (rms[w] >= threshold) {
            if (first == nwin) {
                first = w;
            }
            last = w;
        }
    }
    if (first == nwin) {
        return {};
    }
    const size_t pad = 10; // 200 ms pad
    const size_t start = first > pad ? (first - pad) * win : 0;
    const size_t end = std::min(n, (last + 1 + pad) * win);
    std::vector<float> audio;
    audio.reserve(end - start);
    for (size_t i = start; i < end; ++i) {
        audio.push_back(static_cast<float>(samples[i]) / 32768.0f);
    }
    return audio;
}

tinyasr_models * get_model(const std::string & path, int max_threads) {
    if (g_model.models != nullptr && g_model.path == path) {
        return g_model.models;
    }
    if (g_model.models != nullptr) {
        tinyasr_free(g_model.models);
        g_model.models = nullptr;
        g_model.path.clear();
    }
    const size_t slash = path.find_last_of('/');
    const std::string vad = (slash == std::string::npos ? std::string() : path.substr(0, slash + 1)) + VAD_NAME;
    char err[512] = {0};
    tinyasr_models * models = tinyasr_load_file(path.c_str(), vad.c_str(), err, sizeof err);
    if (models != nullptr) {
        g_model.models = models;
        g_model.path = path;
        // The pool is created once here: a step waits for its slowest thread, so never spread it over the little cores.
        // Unknown clusters (cpu_capacity unreadable): stay at 4, the usual fast-cluster size, rather than spreading
        // a step over the little cores. short: a homogeneous 8-core phone would be faster with 8.
        int threads = pin_to_big_cores();
        if (threads == 0) {
            threads = 4;
        }
        if (max_threads > 0 && threads > max_threads) {
            threads = max_threads;
        }
        tinyasr_set_threads(models, static_cast<uint32_t>(threads));
        LOGI("loaded %s, threads %d", path.c_str(), threads);
    }
    return models;
}

// Appends every "text" field of a tinyasr JSON array (words of a ready piece) to [out], space separated.
void append_texts(std::string & out, const char * json)
{
    const std::string s(json);
    size_t pos = 0;
    while ((pos = s.find("\"text\":\"", pos)) != std::string::npos)
    {
        pos += 8;
        std::string word;
        while (pos < s.size() && s[pos] != '"')
        {
            char c = s[pos++];
            if (c == '\\' && pos < s.size())
            {
                c = s[pos++];
                if (c == 'n' || c == 't')
                    c = ' ';
                else if (c == 'u' && pos + 4 <= s.size())
                {
                    c = static_cast<char>(std::strtol(s.substr(pos, 4).c_str(), nullptr, 16));
                    pos += 4;
                }
            }
            word.push_back(c);
        }
        pos++; // closing quote
        if (word.empty())
            continue;
        if (!out.empty())
            out.push_back(' ');
        out += word;
    }
}

// Decodes [audio] in 100 ms steps, collecting the text of every finished piece. No tinyasr call can be aborted,
// so cancel is checked between steps: at most one step of compute after the request. Shortcut: greedy beam only.
std::string run_file(tinyasr_models * models, std::string language, const std::vector<float> & audio,
                     CancelContext * cancel) {
    char err[512] = {0};
    if (language.empty() && tinyasr_lang_count(models) > 0) {
        language = tinyasr_lang(models, 0); // "auto" without tinylid: the model's first language
    }
    tinyasr_file * file = tinyasr_file_new(models, language.c_str(), 4, err, sizeof err);
    if (file == nullptr) {
        return {};
    }
    tinyasr_file_set_context(file, nullptr, nullptr, CODING_PROMPT, 1.5f);
    const size_t step = 1600;
    std::string text;
    for (size_t i = 0; i < audio.size(); i += step) {
        if (is_cancelled(cancel)) {
            tinyasr_file_free(file);
            return {};
        }
        tinyasr_file_push(file, audio.data() + i, std::min(step, audio.size() - i));
        for (const char * piece = tinyasr_file_next(file); piece != nullptr; piece = tinyasr_file_next(file)) {
            append_texts(text, piece);
        }
    }
    tinyasr_file_finish(file);
    for (const char * piece = tinyasr_file_next(file); piece != nullptr; piece = tinyasr_file_next(file)) {
        append_texts(text, piece);
    }
    tinyasr_file_free(file);
    return trim(text);
}

// Updates [committed] and [partial] from one event array of tinyasr_session_push / _finish. Its events are flat
// objects, each starting with "type"; words carry a "text" field.
void apply_events(const char * json, std::string & committed, std::string & partial) {
    const std::string s(json);
    size_t pos = 0;
    while ((pos = s.find("\"type\":\"", pos)) != std::string::npos) {
        pos += 8;
        const size_t next = s.find("\"type\":\"", pos);
        const std::string body = s.substr(pos, next == std::string::npos ? std::string::npos : next - pos);
        if (body.compare(0, 6, "commit") == 0) {
            append_texts(committed, body.c_str());
        } else if (body.compare(0, 7, "replace") == 0) {
            committed.clear();
            append_texts(committed, body.c_str());
        } else if (body.compare(0, 7, "partial") == 0) {
            partial.clear();
            append_texts(partial, body.c_str());
        }
        pos += body.size();
    }
}

std::string join(const std::string & committed, const std::string & partial) {
    if (committed.empty()) {
        return partial;
    }
    if (partial.empty()) {
        return committed;
    }
    return committed + " " + partial;
}

// The final text: a sentence cut off by the end of the recording has its last word marked "...", which is noise in
// the text field.
std::string final_text(std::string text) {
    text = trim(text);
    while (text.size() >= 3 && text.compare(text.size() - 3, 3, "...") == 0) {
        text.erase(text.size() - 3);
        text = trim(text);
    }
    return text;
}

// Live recognition, one session at a time: audio in, the text so far out.
struct SessionContext {
    tinyasr_session * session = nullptr;
    std::string committed;
    std::string partial;
};

SessionContext g_session;

std::string session_text() {
    return join(trim(g_session.committed), g_session.partial);
}

void session_free() {
    if (g_session.session != nullptr) {
        tinyasr_session_free(g_session.session);
        g_session.session = nullptr;
    }
    g_session.committed.clear();
    g_session.partial.clear();
}

}

extern "C" JNIEXPORT jstring JNICALL
Java_juloo_keyboard2_WhisperNative_transcribeNative(
        JNIEnv * env,
        jobject,
        jstring model_path,
        jstring pcm_path,
        jlong offset_samples,
        jint count_samples,
        jstring language,
        jint threads,
        jobject cancelled) {
    if (model_path == nullptr || pcm_path == nullptr || count_samples <= 0 || offset_samples < 0) {
        return env->NewStringUTF("");
    }

    const std::string model = jstring_to_utf8(env, model_path);
    const std::string pcm = jstring_to_utf8(env, pcm_path);
    std::string lang = jstring_to_utf8(env, language);
    if (lang == "auto") {
        lang.clear();
    }

    std::vector<int16_t> samples(static_cast<size_t>(count_samples));
    std::ifstream input(pcm, std::ios::binary);
    if (!input) {
        return env->NewStringUTF("");
    }
    input.seekg(static_cast<std::streamoff>(offset_samples) * 2);
    input.read(reinterpret_cast<char *>(samples.data()), static_cast<std::streamsize>(samples.size()) * 2);
    if (input.gcount() != static_cast<std::streamsize>(samples.size()) * 2) {
        return env->NewStringUTF("");
    }

    std::vector<float> audio = trim_silence(samples);
    if (audio.size() < 1600) {
        return env->NewStringUTF("");
    }

    pin_to_big_cores(); // the calling thread runs part of every step
    std::lock_guard<std::mutex> lock(g_mutex);
    tinyasr_models * models = get_model(model, threads);
    if (models == nullptr) {
        return env->NewStringUTF("");
    }

    const int seconds = static_cast<int>((audio.size() + 15999) / 16000);
    const auto budget_ms = std::min<long>(45000L, std::max<long>(20000L, static_cast<long>(seconds) * 2000L));

    CancelContext cancel{};
    cancel.env = env;
    cancel.cancelled = cancelled;
    cancel.deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(budget_ms);
    if (cancelled != nullptr) {
        jclass cls = env->GetObjectClass(cancelled);
        cancel.get = env->GetMethodID(cls, "get", "()Z");
        env->DeleteLocalRef(cls);
    }

    return env->NewStringUTF(run_file(models, lang, audio, &cancel).c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_juloo_keyboard2_WhisperNative_warmupNative(JNIEnv * env, jobject, jstring model_path) {
    if (model_path == nullptr) {
        return;
    }
    const std::string model = jstring_to_utf8(env, model_path);
    if (model.empty()) {
        return;
    }
    std::lock_guard<std::mutex> lock(g_mutex);
    get_model(model, 0);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_juloo_keyboard2_WhisperNative_sessionStartNative(
        JNIEnv * env, jobject, jstring model_path, jstring language, jint threads) {
    if (model_path == nullptr) {
        return JNI_FALSE;
    }
    const std::string model = jstring_to_utf8(env, model_path);
    std::string lang = jstring_to_utf8(env, language);
    if (lang == "auto") {
        lang.clear();
    }
    pin_to_big_cores(); // the calling thread runs part of every step
    std::lock_guard<std::mutex> lock(g_mutex);
    session_free();
    tinyasr_models * models = get_model(model, threads);
    if (models == nullptr) {
        return JNI_FALSE;
    }
    if (lang.empty() && tinyasr_lang_count(models) > 0) {
        lang = tinyasr_lang(models, 0);
    }
    char err[512] = {0};
    // low_cpu: the live pass must keep up with real time and measured ~2x cheaper that way; a finished sentence is
    // re-decoded at beam 4 anyway.
    tinyasr_session * session = tinyasr_session_new(models, lang.c_str(), nullptr, 4, 1, err, sizeof err);
    if (session == nullptr) {
        LOGI("session failed: %s", err);
        return JNI_FALSE;
    }
    tinyasr_session_set_context(session, nullptr, nullptr, CODING_PROMPT, 1.5f);
    g_session.session = session;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_juloo_keyboard2_WhisperNative_sessionPushNative(JNIEnv * env, jobject, jbyteArray pcm, jint len) {
    if (pcm == nullptr || len <= 1) {
        return env->NewStringUTF("");
    }
    std::vector<jbyte> bytes(static_cast<size_t>(len));
    env->GetByteArrayRegion(pcm, 0, len, bytes.data());
    std::vector<float> audio(bytes.size() / 2);
    for (size_t i = 0; i < audio.size(); ++i) {
        const int lo = bytes[2 * i] & 0xff;
        const int hi = static_cast<int16_t>(bytes[2 * i + 1] << 8);
        audio[i] = static_cast<int16_t>(lo | hi) / 32768.0f;
    }
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_session.session == nullptr) {
        return env->NewStringUTF("");
    }
    const char * events = tinyasr_session_push(g_session.session, audio.data(), audio.size());
    if (events == nullptr) {
        return env->NewStringUTF("");
    }
    apply_events(events, g_session.committed, g_session.partial);
    return env->NewStringUTF(session_text().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_juloo_keyboard2_WhisperNative_sessionStopNative(JNIEnv * env, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_session.session == nullptr) {
        return env->NewStringUTF("");
    }
    const char * events = tinyasr_session_finish(g_session.session);
    if (events != nullptr) {
        apply_events(events, g_session.committed, g_session.partial);
    }
    const std::string text = final_text(session_text());
    session_free();
    return env->NewStringUTF(text.c_str());
}
