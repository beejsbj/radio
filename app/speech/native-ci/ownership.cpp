// Synthetic capture with a real TurnDetector and VoicePipeline, no inference.
#include "speech_core/pipeline/voice_pipeline.h"
#include <algorithm>
#include <cassert>
#include <future>

using namespace speech_core;
using namespace std::chrono_literals;

namespace {
std::promise<void> polling, resume, delivered, rejected, recovered;
struct Detector final : VADInterface {
    float process_chunk(const float* data, size_t) override { return *data == 0 ? 0 : 1; }
    void reset() override {}
    int input_sample_rate() const override { return 16000; }
    size_t chunk_size() const override { return 512; }
};

struct Silent final : TTSInterface {
    void synthesize(const std::string&, const std::string&, TTSChunkCallback) override { std::abort(); }
    int output_sample_rate() const override { return 16000; }
};

struct Decoder final : STTInterface {
    std::vector<float> input;
    bool streamed = false;
    bool recovering = false;
    int input_sample_rate() const override { return 16000; }
    bool supports_streaming() const override { return true; }
    PartialResult push_chunk(const float* samples, size_t count) override {
        input.insert(input.end(), samples, samples + count);
        if (!recovering && std::find(samples, samples + count, .25f) != samples + count) {
            recovering = true;
            recovered.set_value();
        }
        return {};
    }
    TranscriptionResult end_stream() override {
        streamed = true;
        return {};
    }
    TranscriptionResult transcribe(const float*, size_t, int) override { std::abort(); }
};
} // namespace

void TTSInterface::synthesize_with_options(const std::string&, const std::string&,
        const TtsSynthesisOptions&, TTSChunkCallback) { std::abort(); }

namespace speech_core {
void before_snapshot() {
    static int polls = 0;
    if (++polls == 2) {
        // A's prefix has been fed. No sealed job was queued when the worker checked.
        polling.set_value();
        resume.get_future().wait();
    }
}
} // namespace speech_core

int main() {
    Detector vad;
    Silent tts;
    Decoder decoder;
    AgentConfig config;
    config.mode = AgentConfig::Mode::TranscribeOnly;
    config.vad.min_speech_duration = .15f;
    config.vad.min_silence_duration = .3f;
    config.max_utterance_duration = 0;  // Let one stretch outgrow the source limit.
    config.warmup_stt = config.eager_stt = false;
    config.emit_partial_transcriptions = true;
    config.partial_transcription_interval = .02f;
    VoicePipeline pipeline(decoder, tts, nullptr, vad, config, [&](const PipelineEvent& event) {
        if (event.type == EventType::StretchFailed) {
            assert(event.stretch_id == 2);
            rejected.set_value();
        }
        if (event.type != EventType::TranscriptionCompleted) return;
        assert(event.stretch_id == 1 && event.input_generation == pipeline.input_generation());
        assert(decoder.streamed && event.source_pcm && event.source_pcm->size() == 17280);
        assert(decoder.input == *event.source_pcm && "decoder mixed samples across stretches");
        delivered.set_value();
    });
    assert(pipeline.enable_source_bound_transcription());
    pipeline.start();
    const auto generation = pipeline.input_generation();
    auto feed = [&](size_t frames, float value) {
        std::vector<float> samples(frames * vad.chunk_size(), value);
        assert(pipeline.push_source_bound_audio(generation, samples.data(), samples.size()));
    };
    feed(20, 0);
    feed(10, .5f);
    assert(polling.get_future().wait_for(5s) == std::future_status::ready);
    assert(!decoder.input.empty());
    feed(31, 0);   // Seal A while the worker is between the queue check and snapshot.
    feed(15, -.5f); // B now has more samples than the prefix, fewer than sealed A.
    resume.set_value();
    assert(delivered.get_future().wait_for(5s) == std::future_status::ready);

    // Outgrow the limit while B streams. Its rejection must free the stream for C.
    feed(VoicePipeline::kMaxSourceSamples / vad.chunk_size(), -.5f);
    std::this_thread::sleep_for(200ms);
    feed(31, 0);
    assert(rejected.get_future().wait_for(5s) == std::future_status::ready);
    feed(15, .25f);
    assert(recovered.get_future().wait_for(5s) == std::future_status::ready && "rejected stretch kept the stream");
    pipeline.stop();
}
