# Open full-duplex voice models as a third voice architecture (T-275)

Scouted 2026-12-14. Read-only: nothing was signed up for, spent, or downloaded beyond README-sized files, and no phone or bjslab service was touched. "Primary" below means the model card, repository, paper or pricing page that owns the claim; "secondary" is marked where I had to use it. Numbers I computed or guessed are marked **estimate**.

## The answer in short

- **"Haru" is real.** It is **Haru-4B** from Higurashi, a Japanese lab: an Apache-2.0, 4B-backbone, native full-duplex speech-to-speech model released 2026-11-13, with a 122B mixture-of-experts sibling released 2026-12-03. Burooj's recollection that it is open and full duplex is correct. **OpenRouter does not carry it**, and neither does any other hosted API I found.
- **Haru is a research base model, not an assistant.** Its own card says it "does not follow instructions the way an assistant does" and "is not a reliable source of facts". It does not cover Hindi, Urdu or Kashmiri.
- **For Radio it can only be a conversation layer, and it needs a GPU.** Nothing here runs on the S23+ or on bjslab. The cheapest honest test is on Burooj's own Mac, at no cost, before any rented GPU.
- **Ranking for Radio:** (1) Haru-4B, **for the experiment only** (not as a shipped default until its codec licence is settled), (2) Moshi (Kyutai) / PersonaPlex, (3) NemotronLabs VoiceChat 11B. Reasons are under "Ranking for Radio"; the ADR 0002 fit is under "Fit with Radio".

## What "Haru" is

| | |
|---|---|
| Model | [`higurashi-ai/Haru-4B`](https://huggingface.co/higurashi-ai/Haru-4B), code at [`higurashi-ai/Haru`](https://github.com/higurashi-ai/Haru) (Apache-2.0, 1.4k stars, created 2026-11-12) |
| Sibling | [`Haru-122B-A10B-Preview`](https://huggingface.co/higurashi-ai/Haru-122B-A10B-Preview), continually pretrained from Qwen3.5-122B-A10B |
| Maker | Higurashi (`higurashi-ai`); [technical blog](https://blog.higurashi.ai/melte/haru4b/) |
| Spelling | "Haru" is the exact name; the Hugging Face tags are `haru`, `full-duplex`, `speech-to-speech`. Searches for near-names turned up nothing else called Haru. |

How it works, from [the model card](https://huggingface.co/higurashi-ai/Haru-4B) and [README](https://github.com/higurashi-ai/Haru): every 133 ms (7.5 Hz) the model takes one frame of the user's audio and emits one frame of its own audio plus text. The user's audio, the model's previous audio and the model's previous text are summed into one position of a Qwen3.5-4B language model, so listening and speaking never wait for each other. Audio is a continuous 64-dimensional latent produced in one MeanFlow step, with no discrete audio tokens. A text "character card" sets the persona and a 3-second to 3-minute reference clip sets the voice; Haru ships with no voices.

## Candidates

Each row was checked against the model's own card or repository unless marked. "FD" = full duplex.

| Model | Licence | Params | Languages | True FD? | Latency claim (source) | Hardware | Hosted |
|---|---|---|---|---|---|---|---|
| **Haru-4B** ([card](https://huggingface.co/higurashi-ai/Haru-4B)) | Apache-2.0 for Haru's weights and code; its audio codec holds Microsoft VibeVoice tokenizer parameters, whose model card adds **research-only use terms** (unresolved; see "Licence risks") | 5B on disk (Qwen3.5-4B backbone) | en, es, pt, de, fr, zh, ja, ru, ko. Training data covers 160+ languages ([blog](https://blog.higurashi.ai/melte/haru4b/)), but only these nine are supported | Yes, native | ~65 ms end to end on an M1 Max, int8, own Swift/Metal app, wired mic and headphones, **excluding up to 133 ms of framing**; one step plus codec ≈15 ms on a B300 ([blog §3.2](https://blog.higurashi.ai/melte/haru4b/)). Independent: ~37 ms/frame and ~200 ms client p50 on an RTX 3090 ([issue #15](https://github.com/higurashi-ai/Haru/issues/15), a user report) | NVIDIA GPU, ~12 GB ([card](https://huggingface.co/higurashi-ai/Haru-4B)); Apple silicon via MLX; GGUF via speech.cpp, Q8_0 6.62 GB ([GGUF card](https://huggingface.co/sakasegawa/Haru-4B-GGUF)) | None. HF says "not deployed by any Inference Provider" |
| **Haru-122B-A10B-Preview** ([card](https://huggingface.co/higurashi-ai/Haru-122B-A10B-Preview)) | Apache-2.0 weights; the codec is the same Microsoft VibeVoice tokenizer as Haru-4B, listed as MIT in the card but with the same **research-use caveat** (see "Licence risks") | 123B, 10B active | Same nine | Yes | 25 ms step on an RTX PRO 6000, 5.36× real time ([speech.cpp measurements](https://github.com/nyosegawa/speech.cpp/blob/main/docs/models/haru.md)) | ~247 GB bf16; NVFP4 on one Blackwell GPU; 80 GB file | None |
| **Moshi** (Kyutai) ([card](https://huggingface.co/kyutai/moshiko-pytorch-bf16), [repo](https://github.com/kyutai-labs/moshi)) | Weights CC-BY 4.0; repo Apache-2.0 (GitHub metadata) | 8B on its Hugging Face page (7,687,729,152 BF16 parameters in the checkpoint). Kyutai's [README](https://github.com/kyutai-labs/moshi) calls the *Temporal Transformer* 7B, not the whole model | English | Yes, the original | 160 ms theoretical, ~200 ms practical on an L4 ([README](https://github.com/kyutai-labs/moshi)) | 24 GB GPU for PyTorch; MLX 4/8-bit for Mac and iPhone | Scaleway Managed Inference on an L4 node ([Scaleway page](https://labs.scaleway.com/en/moshi/)); price not checked |
| **PersonaPlex-7B-v1** (NVIDIA) ([card](https://huggingface.co/nvidia/personaplex-7b-v1), gated: the page is public, the files need a Hugging Face login and accepted terms) | NVIDIA Open Model License, card adds CC-BY-4.0, "ready for commercial use" | 8B on its Hugging Face page (8,371,408,896 BF16 parameters; the card text and the model's name say 7B); Moshi weights, fine-tuned on Fisher English | English | Yes | FullDuplexBench: smooth turn-taking latency 0.170 s, interruption latency 0.240 s (card) | Tested on A100 80 GB; supports A100, H100 | fal.ai's catalogue API listed `fal-ai/personaplex` and `/realtime` on 2026-12-14, but fal's own model pages for both now return 404 (checked the same day), so I treat it as not available |
| **NemotronLabs VoiceChat 11B** (NVIDIA) ([card](https://huggingface.co/nvidia/NVIDIA-NemotronLabs-VoiceChat-11B)) | OpenMDW-1.1 | 11B (Nemotron Nano v2 9B backbone) | English | Yes; has a tool-calling channel | ~450 ms turn-taking (448 ms), interruption 480 ms (card, FullDuplexBench) | A100, H100, RTX-6000-class; tested on H100; the card recommends NVIDIA's inference container for streaming | NGC catalogue entry exists; I did not open it (it needs an NVIDIA sign-in) |
| **Human-1** (Josh Talks / VoiceArena) ([card](https://huggingface.co/VoiceArena/Human-1)) | CC-BY-4.0 | Moshi-sized (built on `moshiko`; the card does not print a count) | **Hindi only** | Yes | None stated | Same class as Moshi (24 GB) | None |
| **MiniCPM-o 4.5** (OpenBMB) ([card](https://huggingface.co/openbmb/MiniCPM-o-4_5)) | Apache-2.0 | 9B | Speech: English and Chinese. Text and vision: 30+ languages | Yes, in "omni" duplex mode with video; the card marks "half-duplex speech live streaming" as under development | Text time-to-first-token 0.6 s (card table); no turn-taking latency stated | Official duplex: NVIDIA GPU with ≥28 GB. Quantised: int4 11 GB; llama.cpp-omni duplex needs an Apple M4 Max with 24 GB or an NVIDIA GPU with ≥12 GB | None checked |
| **Realtime-Venus** (Ant Group, inclusionAI) ([card](https://huggingface.co/inclusionAI/Realtime-Venus), [paper](https://arxiv.org/abs/2609.13814)) | Apache-2.0 | 9B (Qwen3-8B backbone) | English, Chinese | Yes, with video | None stated in the card | Not stated in what I read | None |
| **Qwen3-Omni** (Alibaba) ([tech report](https://arxiv.org/html/2509.17765v1)) | Not checked this session | 30B-A3B | Speech *input* 19 languages **including Urdu (`ur`)**; speech *output* 10, none of Urdu, Hindi or Kashmiri | **No.** It takes turns (secondary: [Dograh's roundup](https://www.dograh.com/hub/blogs/open-source-speech-to-speech-models), which lists Qwen3-Omni as turn-taking while Moshi, PersonaPlex and VoiceChat are full duplex; a catalogue, [fullduplex.ai](https://www.fullduplex.ai/models), tags it full duplex) | Text TTFT 1.0 s at int4 (MiniCPM-o card's comparison table) | 20.3 GB at int4 | Alibaba Cloud's "Qwen-Omni Realtime" is hosted (113 input languages per [Alibaba docs](https://www.alibabacloud.com/help/en/model-studio/s2s-model)); not open |
| **Hertz-dev** (Standard Intelligence) ([repo](https://github.com/Standard-Intelligence/hertz-dev)) | Apache-2.0 (GitHub metadata) | Not verified | Not verified | Billed as full-duplex base model | Not verified | Not verified | None |
| **Freeze-Omni** (VITA) ([repo](https://github.com/VITA-MLLM/Freeze-Omni)) | **No licence detected** by GitHub (`NOASSERTION`) | Qwen2-7B-Instruct, frozen | zh, en | Duplex by chunk-level state prediction | Per-stage latency chart in the README; I did not read the numbers | "High-performance GPUs" | None |
| **SALMONN-omni** (ByteDance, Tsinghua) | Paper; repo is Apache-2.0 | n/a | English | Paper only; the one released model from that repo is ELLSA, a vision-and-action duplex model ([repo](https://github.com/bytedance/SALMONN)) | n/a | n/a | n/a |

Not checked at the source, only seen on [fullduplex.ai](https://www.fullduplex.ai/models) (a third-party catalogue): Raon-SpeechChat-9B (listed non-commercial), KAME, DuplexCascade, Lychee-FD, LLM-jp-Moshi (Japanese), Kyutai's Hibiki (translation). Treat the catalogue as a pointer, not evidence. Its latency figures differ from the model cards (for example it lists Human-1 at 2,021 ms, which Human-1's card does not state).

**Closed full-duplex services** (out of scope here, listed for context): GPT-Live, Gemini Live, Grok Voice, Amazon Nova Sonic.

### The latency numbers are not comparable

Haru's 65 ms is the model step plus audio I/O on a laptop, and it excludes the 133 ms of framing and the network. Moshi's 200 ms and PersonaPlex's 170 ms are "time until the agent starts answering" on a benchmark. VoiceChat's 448 ms is the same benchmark metric on a larger model. None of these includes a phone microphone, Bluetooth (Haru's README says it adds 100 ms or more), or a mobile network. Expect at least the framing delay plus the network round trip on top of any figure above.

### Languages: Urdu, Hindi, Kashmiri

- **Hindi:** only Human-1, and it is Moshi-class with a quality cost its card admits: in a human rating, about 53% of replies were appropriate to the prompt and about 42% were complete. It is a research artefact, not a Hindi assistant.
- **Urdu:** no open full-duplex model supports it. Qwen3-Omni *understands* Urdu speech but cannot speak it and is not duplex.
- **Kashmiri:** nothing found in any of these models' cards.
- **Haru outside its nine languages degrades.** One user tried Slovak ([issue #20](https://github.com/higurashi-ai/Haru/issues/20)): it understood but answered in English, and when forced into Slovak the text was "a mess". French, which *is* supported, had garbled audio at the end of utterances in one report ([issue #15](https://github.com/higurashi-ai/Haru/issues/15)). Both are single user reports. Neither tells us about Hindi or Urdu, but it is the pattern to expect.
- Burooj's bots speak English with him today, so English is the first test; the language gap is a reason to keep direct mode for Urdu, Hindi and Kashmiri, not a blocker for an English experiment.

## Ranking for Radio

1. **Haru-4B, first for the experiment, not for a shipped default.** Apache-2.0 weights, nine languages, runs on a 12 GB GPU or an Apple-silicon Mac, a stated 133 ms frame, and no tool channel, which suits ADR 0002. Against it: a research base model that does not follow instructions, an **unresolved codec licence** (VibeVoice's card says research use only; see "Licence risks"), and young code (first release 2026-11-13). **Condition for keeping it first:** Radio uses it only as Burooj's own research and development experiment, with Radio's synthetic bot voices and no cloned real person. If Higurashi does not clarify the codec terms (issue #19), or Radio is ever meant to ship Haru to anyone else or serve Burooj Inc., Moshi or PersonaPlex becomes first, because they carry no such clause.
2. **Moshi, or PersonaPlex if its gate is acceptable.** PersonaPlex is Moshi fine-tuned for persona and voice control, with the best published turn-taking numbers I read (0.170 s, 0.240 s on interruption) and a commercial-use statement, but it is English only, gated behind a Hugging Face login, and I could not find a live hosted endpoint for it. Moshi has no gate, CC-BY 4.0 weights, Mac and iPhone builds and a managed host, but it is the oldest of the set and, per its card, cannot use tools.
3. **NemotronLabs VoiceChat 11B.** The most assistant-like open model (second on VoiceBench, tool calling), but it is 11B, tested only on data-centre GPUs, English only, about 450 ms, and its tool channel is the thing ADR 0002 forbids the live voice to use. It would only make sense with that channel left empty.

Watch, don't rank: **Human-1**, the only Hindi full-duplex model, because its output is a research artefact today (about half of replies on-topic). **Realtime-Venus**, because its asynchronous delegation is the closest published idea to Radio's hand-off, but it makes the *model* start the delegation, the opposite of ADR 0002.

## Where it can run

### Hosted

- **OpenRouter: no.** I read its public model list on 2026-12-14 (469 models). Nothing matches Haru, Moshi, PersonaPlex, VoiceChat or MiniCPM-o. The only models with audio *output* are `openai/gpt-audio` and `openai/gpt-audio-mini` (turn-based chat completions, not duplex), plus two Google music models. OpenRouter's speech endpoints are separate text-to-speech and transcription APIs.
- **Other hosts:** Hugging Face Inference Providers: none for Haru. fal.ai: no Haru; its PersonaPlex model pages return 404 (see the table). Scaleway offers Moshi on an L4 node (price not checked). I found no per-minute price for any open full-duplex model, because none is sold that way.
- **For scale, today's live mode:** [GPT-Live costs $0.05 per minute active and $0.02 standby](https://developers.openai.com/api/docs/pricing), so the approved $10 buys about 200 minutes of talking, before backend model charges.

### On bjslab (read over ssh: `nproc; free -g; lspci`)

bjslab is an **Intel Core i7-6700HQ laptop**: 4 cores and 8 threads at 2.6 GHz (AVX2 and FMA, no AVX-512), 15 GiB RAM with about 9 GiB available, and a GeForce GTX 960M (Maxwell, a 2016 laptop part). `nvidia-smi` is not installed, so the GPU has no driver and I did not probe its memory. It is not a usable GPU for these models either way.

- Haru's own measurements ([speech.cpp, Speed table](https://github.com/nyosegawa/speech.cpp/blob/main/docs/models/haru.md)): the CPU path of Haru-4B Q8_0 runs a step in 0.118 s on an **Apple M5**, against a budget of 0.133 s, which is just inside it. The same page says F16 reaches only 0.21× real time on an **i9-9900K**, "too slow to keep up".
- **Estimate:** the 6700HQ is a 4-core laptop chip from 2015, so it should be slower than that i9-9900K. Expect well under 1× real time, and it would crowd out the other services. This is a judgement from those figures, not a measurement; I cannot measure it without a 6.6 GB download.
- Verdict: **no.** Moshi (24 GB GPU) and VoiceChat (A100/H100) are further out of reach.

### On a rented GPU (cost only; nothing rented)

[RunPod's pricing page](https://www.runpod.io/pricing) (updated 2026-12-11; per-second billing, on-demand pods; it needs an account, which I did not make):

| GPU | $/hour | Fits |
|---|---|---|
| RTX A5000, 24 GB | 0.27 | Haru-4B (~12 GB), Moshi (24 GB class) |
| RTX 3090, 24 GB | 0.50 | same |
| L4, 24 GB | 0.69 | same; Moshi's "200 ms" was measured on this card |
| RTX 4090, 24 GB | 0.89 | same |
| A100 PCIe, 80 GB | 2.09 | PersonaPlex (tested on A100 80 GB), VoiceChat |
| RTX Pro 6000, 96 GB | 2.69 | Haru-122B NVFP4 (80 GB file) |

A two-hour Haru-4B session on an RTX 3090 is about **$1** (estimate from the table, before storage and the model download). This needs Burooj's yes for each test, because it is a sign-up, a spend outside the $10 of OpenAI credit, and his raw voice leaving the phone.

### On the S23+: no

- Haru-4B's smallest working file is Q8_0 at **6.62 GB** (the speech.cpp docs report 6.90 GB peak memory). Q4_K at 4.52 GB breaks: the docs say its text "breaks" into "runs of punctuation and stray characters". Radio's own [bake-off](2026-12-13-voice-bakeoff.md) found the phone at about 7.1 of 7.2 GB RAM used, so a 6.6 GB model has nowhere to live.
- Compute: that same bake-off measured Kokoro and Supertonic text-to-speech at about **6× slower than real time** on this phone while locked, with Radio confined to the little cores. A 4B duplex model must finish a step every 133 ms. **This rests on a locked-phone benchmark**, where Android confined Radio to the three little cores; the screen-on rerun in that note's recipe is **still pending**, so the speed half of this verdict is provisional. The memory half stands either way: a 6.6 GB model does not fit beside a phone already at ~7.1 of 7.2 GB used.
- No Android runtime exists in any Haru repository I read (PyTorch, MLX, vLLM-Omni, llama.cpp-based `haru_llama`, speech.cpp for Metal, Vulkan and CPU). I did not check whether speech.cpp's Vulkan path builds for Android.
- Moshi has MLX builds for iPhone, which is an iPhone, not Android.

## Fit with Radio

### ADR 0002: the app starts hand-offs, never the live voice

- **No tool channel is not safety.** Haru cannot *act*, but it can still *say* it acted ("I've booked it"). That is the failure ADR 0002 records for GPT-Live, which announced backend actions it had not taken ([forum test](https://community.openai.com/t/gpt-live-1-1-the-voice-model-announces-a-backend-action-without-delegating-so-the-tool-is-never-called/1419303)), and Haru's card makes it more likely, not less: the model is "not a reliable source of facts" and "does not follow instructions the way an assistant does". Radio's rule that anything that changes Burooj's world goes through the bot's own run protects the world, not what Burooj *hears said*. What would keep Haru from claiming an action has to be built around it. None of this is tested: (i) a **judge-gated relay**, where the app reads Haru's text stream (it emits its own words as text) and the judge checks each utterance for claims of action or fact; (ii) **holding its words back**, buffering or muting its audio until a check passes, which costs the latency duplex exists to save; (iii) **limiting its job to presence** (backchannels, "one moment"), with a card that forbids statements about actions, and silencing it when it strays. So the ADR 0002 fit is an open design problem, not something the architecture settles.
- **The app still needs Burooj's words as text.** Haru's text stream is the model's speech, not a transcript of the user (from the architecture description; I found no user transcript output). So the phone must keep running its own speech-to-text on Burooj's turns, as direct mode does, to feed the judge. That is consistent with the ADR ("the app turns each of Burooj's turns into text").
- **The hard gap: telling the model something mid-call.** GPT-Live has `session.thinking.append` and `commentary.append` to pass the live voice a silent progress note or a result to speak. The Haru, Moshi and PersonaPlex code and cards I read document only audio in, audio and text out, and a persona card fixed at session start. I found no way to inject text mid-conversation. So "the live voice speaks the result once the run finishes" has no direct equivalent. Options, none tested: (a) mute Haru and speak the bot's result through the existing direct-mode text-to-speech in the bot's voice. **This changes ADR 0002's live-mode contract**, which says the live voice "speaks the result once the run has finished"; if Radio's text-to-speech speaks it instead, the ADR needs an amendment (and the glossary's **Live voice** and **Live mode** entries with it) before anyone builds it. (b) rebuild the session with a card that contains the result: this keeps the contract, but it is still Haru speaking, so the false-claim risk above stays.
- **Haru is a poor reader of a result.** Its card says it does not follow instructions like an assistant. Asking it to relay a bot's answer faithfully is exactly the job a base model does badly. This is the largest fit risk.
- **Models with their own tool or delegation channel conflict with ADR 0002 unless that channel is left empty.** VoiceChat ("first open full-duplex model to support tool calling") and Realtime-Venus (emits in-stream `<delegate>` requests) are built to start work themselves. They could be run with no tools defined, and then they are Haru-shaped with more latency.
- **Probable role:** Haru as the *ear and the presence* (listens, backchannels, handles barge-in while the bot works), with direct-mode text-to-speech for the content. That is a hybrid, and it is a different product from "GPT-Live without OpenAI".

### Privacy: Burooj's voice leaving the phone

- **Today:** direct mode transcribes on the phone, so audio stays put. Live mode already sends his voice to OpenAI.
- **A model on a rented GPU or any hosted host receives raw audio of him, continuously**, plus the reference clip if he clones a voice. That is the same exposure as live mode, to a smaller and less accountable party. It is a downgrade from direct mode, so it needs **Burooj's consent for each test**, not a standing yes.
- **The private option is a machine he owns.** Haru ships a native macOS app (`haru_mlx`). His Mac is an M1 with 16 GiB (read here with `sysctl`), so audio need not leave his own network if the phone reaches it over his private network.
- **Voice cloning:** Haru speaks in any reference clip it is given. The card says "only use voices you have the right to use". For Radio that means Burooj's own bot voices only.

### Licence risks (ADR 0003 spirit)

ADR 0003 is about code under non-commercial licences, but its reason is "in case Cockpit ever serves Burooj Inc."; weights are the same kind of question.

- **Haru: Apache-2.0 weights and code, with an unresolved codec question.** I read the [VibeVoice-1.5B model card](https://huggingface.co/microsoft/VibeVoice-1.5B) myself. Its metadata says `license: mit`, but the card also says: the model "is limited to research purpose use"; it "is not intended or licensed for" "Real-time or low-latency voice conversion – telephone or video-conference 'live deep-fake' applications"; and "We do not recommend using VibeVoice in commercial or real-world applications without further testing and development. This model is intended for research and development purposes only." Haru's own notices and 122B card call the codec parameters MIT ([card](https://huggingface.co/higurashi-ai/Haru-122B-A10B-Preview)), and an open [issue #19](https://github.com/higurashi-ai/Haru/issues/19) (no reply when I read it) asks which VibeVoice release they come from and whether these restrictions apply. I could not settle that. **What it means for Radio:** a personal research experiment, with Radio's synthetic bot voices and no cloned real person, sits inside "research and development". Anything else does not clearly sit inside it: Haru is a real-time, low-latency spoken dialogue model that speaks in a reference clip's voice, which is close to the excluded scenario, and a shipped or Burooj-Inc. use would be "commercial or real-world". So Haru stays first for the experiment only, and drops behind Moshi and PersonaPlex for anything beyond it unless Higurashi clarifies or the codec is replaced.
- **Moshi and Human-1:** CC-BY 4.0, which allows commercial use with attribution.
- **PersonaPlex:** NVIDIA Open Model License; the page says "ready for commercial use". The files are gated behind a Hugging Face login, which counts as a sign-up for this scout.
- **Freeze-Omni:** no licence file; reference only under ADR 0003.
- **No code was copied or adapted** while writing this note.

## First experiment

**Name:** "Hear Haru-4B on the Mac, at no cost."

1. **Setup (Burooj's yes needed for the download, about 10 GB):** build the macOS app from [`haru_mlx/swift`](https://github.com/higurashi-ai/Haru/blob/main/haru_mlx/swift/README.md) on the M1, or run `speech talk haru-4b:q8_0 --live` from speech.cpp (6.62 GB). Wired headphones, per Haru's README.
2. **Voice and card:** a clip of one of Radio's own bot voices (a Kokoro render of Hermes), and a character card that says Hermes is a warm messenger who does not make claims about facts.
3. **Judge it on four things only:** does it stay quiet while he thinks, does it back-channel naturally, does a barge-in stop it cleanly, and does it say anything false when he asks it to relay a sentence. Pass mark for a *next step*: the first three are better than GPT-Live and the fourth is tolerable with a fixed script.
4. **What it cannot tell us:** M1 speed. Haru's 65 ms was on an M1 Max with 400 GB/s memory bandwidth. A base M1 has far less. **Estimate:** it will be borderline against the 133 ms budget at 8-bit. If it stutters, that is the machine, not the model, and the next step is a rented 24 GB GPU.

**Cost:** $0 for the Mac run. If it earns a second step, a rented RTX 3090 for about two hours is **about $1** (RunPod's listing); that needs Burooj's yes because it is a sign-up, a spend outside the approved $10, and his raw voice leaving the phone (consent for each test).

**Second step, only if the first earns it, and only with Burooj's consent for that test:** it streams his raw microphone audio off the phone to a server he chooses, either his own Mac over his private network or a rented GPU, which direct mode never does. The consent applies to both; the Mac keeps the audio in his own hands and the rented machine does not. (Step one, talking to Haru on the Mac with the Mac's own microphone, does not involve the phone.) Let the phone talk to a Haru server over a WebSocket (Haru's web client and `speech serve` both expose one; speech.cpp's is `/v1/dialogue`) with Radio's existing direct-mode speech-to-text and text-to-speech kept running beside it for the judge and for speaking bot results. Do not build a Kotlin client before step one has been heard.

## What this note did not do

- Nothing was run. Every latency, size and licence figure comes from a model card, repository, pricing page or paper, or from a third party where marked. No model weights beyond README files were downloaded; the 1 GB rule held.
- I did not read Hertz-dev's blog, Freeze-Omni's latency chart, Qwen3-Omni's licence, Scaleway's Moshi price or NVIDIA's NGC listing.
- **Open items, not checked:** device specs beyond what I read (bjslab's GTX 960M memory, the S23+'s memory bandwidth, the Mac's exact Haru speed, all unmeasured); Hertz-dev (parameters, languages, latency), Freeze-Omni (latency numbers) and Qwen3-Omni (licence).
- I did not check whether speech.cpp builds for Android, or whether Haru can take text injected mid-session beyond what the cards and READMEs document.
- Hugging Face model pages and GitHub change daily in this field. The Haru repo had a release on 2026-12-07; re-read before acting.
