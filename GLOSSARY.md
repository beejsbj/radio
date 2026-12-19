# Cockpit Radio

Cockpit's presence on Burooj's S23+: a native Android app for talking to his bots by voice and in chat, and later the phone's senses and hands for Cockpit.

## Language

### The app

**Cockpit Radio**:
The Android app that is how Cockpit operates on the phone. Short form: CP Radio. "Cockpit" alone still means the whole system: the CLI, handbook and tracker.
_Avoid_: Cockpit app, familiar, earshot, phone app, companion app

### Who you talk to

**Bot**:
A persistent assistant with its own memory, tools and approvals, such as Otto, Rose, Klaw, Cook, Coach or the accountant. The bot is the brain; the app never is.
_Avoid_: agent, assistant, profile

**Hermes**:
The messenger bot and Cockpit's custodian. On Cockpit Radio, Hermes is the voice between Burooj and his other bots: he speaks every cue, and in live mode he also chats and relays.
_Avoid_: the middle thing, operator, front desk

**Default bot**:
The bot that gets an ask when Burooj names no one. Otto.
_Avoid_: chief of staff, front door, orchestrator

**Conversation**:
Everything Burooj and one bot have said to each other in Cockpit Radio, as one continuous thread that does not split when Hermes Agent resets its session. The backend keeps it, and the phone keeps its own copy so it opens at once without signal. What Burooj says to the same bot in Telegram or the web is not part of it (`docs/adr/0004`).
_Avoid_: chat, thread, session (a session is Hermes Agent's own, and resets)

**Bot Chat**:
A bot's Hermes Agent session titled exactly "Bot Chat", the only place a bot can message other bots. Radio shows it as one more conversation with that bot, read from the session itself rather than kept by Radio (`docs/adr/0006`); Burooj talks there, in Radio, the Desktop or the Webapp, and other bots deliver into it.
_Avoid_: bot room, group chat (a Hermes Agent group chat is something else)

**Backend**:
The system that hosts the bots and their conversations. Hermes Agent is the main one; Threebot is the other the app must stay able to use.
_Avoid_: server, host, gateway

**Hermes Agent**:
The agent software on bjslab that runs Burooj's bots. Not to be confused with Hermes, one of the bots it runs.
_Avoid_: Hermes (for the software)

### Keeping the conversation

**Watermark**:
The newest history position the phone has stored for a bot's conversation. The next catch-up fetches what is newer than it.
_Avoid_: cursor (a cursor is where a walk resumes, not how far the conversation reaches), high-water mark

**Gap**:
The range of history positions below the watermark that a catch-up cut short had not yet reached, kept until a later catch-up has fetched it. There is one per bot: a second cut-short walk widens it.
_Avoid_: hole (a hole is a gap nobody remembers, which the phone never leaves), missing range

**Log id**:
The name of the backend's history log, made when its file is created and sent with every history page. Positions only mean something inside one log, so when it changes the phone forgets the positions it holds (the messages stay) and syncs again from the newest page.
_Avoid_: epoch (the epoch names one run of the backend's event stream, and changes at every restart; the log id does not)

### Voice

**Call**:
A spoken conversation with a bot that stays open until Burooj ends it or it goes idle.
_Avoid_: session, voice chat

**Voice message**:
A message Burooj records to a bot, by tap, by hold, or by saying "Hey Rose, message:", and sends whole as the words the phone recognised (the audio is never kept). Unlike a call, it has no live voice and no gate, and it can be sent while the bot is busy: it is queued in the outbox and goes out in order, and whether it interrupts the running turn is the gateway's busy-input setting, as for a typed message. The bot's answer comes back as a voice reply.
_Avoid_: voice note, dictation

**Voice reply**:
A bot's answer to a voice message, marked as such by the plugin. It is text on the screen, and it is spoken: by itself on a headset or with the speaker allowed, otherwise from a notification when tapped. A typed message's reply is never a voice reply and never plays by itself.
_Avoid_: voice message (that is Burooj's side)

**Gate**:
On a hands-free call with a usable voice print, the gate checks whose voice it hears and whether a line is for a bot. It closes after quiet or a rejected aside. Naming a bot opens it again. Push-to-talk uses the press. Without a print, hands-free calls can pass along other voices and asides.
_Avoid_: filter, wake check

**Aside**:
Something Burooj says to someone in the room during a call. A rejected aside in guarded Direct starts no bot work and stays out of bot history, the transcript and feedback. The judge can receive the words and can misclassify them.
_Avoid_: side remark, interjection, room line (in prose; the code's tests say "a line to the room")

**Admission**:
On enrolled hands-free Direct calls the app always waits for authority before starting work. There is no switch. A clear address (“Otto, …”) or a positive judge verdict can admit a line. Mentioning Otto (“tell Otto I said hi”) does not call him. The engine waits up to four seconds per judge question, with earlier questions settled first. Without a verdict, even on the first line, it holds an unnamed turn and asks who it was for. Say the bot’s name within ten seconds of the hold to claim one turn. After overlapping holds, repeat the whole request with the name. The engine calls this Isolated with NameOnly. Its raw Open default allows unnamed lines when the judge is off. Its Fast path can start a tool before the judge intervenes. The app offers neither as a Direct alternative.
_Avoid_: send mode, gating mode

**Own-voice check**:
The gate's first test: whether a stretch of speech in a hands-free call is Burooj's, by comparing it with his voice print. Speech that fails it, or that it cannot judge, never leaves the phone.
_Avoid_: voice filter, speaker verification

**Voice print**:
The numbers that describe Burooj's voice, made when he enrols by reading a passage aloud, and kept only on the phone. Never audio.
_Avoid_: fingerprint, embedding, voiceprint

**Cue**:
A short pre-recorded sound or phrase in Hermes's voice, such as "asking Otto" or the sound while a tool runs.
_Avoid_: filler, earcon, clip

**Live voice**:
The fast speech-to-speech model Burooj hears in live mode, such as GPT-Live or Gemini Live. It speaks as Hermes and is never a bot itself.
_Avoid_: front model, voice agent, realtime bot

**Live mode**:
A call in which the live voice, speaking as Hermes, chats with Burooj and the app hands work to the bot.
_Avoid_: duplex mode, realtime mode

**Direct mode**:
A call without a live voice: the phone turns speech into text, the bot answers, and the phone speaks the answer in that bot's own voice. Hermes only gives cues.
_Avoid_: fallback mode, turn-by-turn mode, cascade

**Hand-off**:
The app passing a job to the bot during a call, when the judge hears an ask or a change, and waiting for the result. The live voice never starts one itself.
_Avoid_: delegation, escalation

**Verified result**:
A hand-off report that matches both the finished bot run and independent evidence of the outcome at the destination. The phone plays two rising notes before reading it, even after a switch to Direct. The answer can describe a failed action. Live conversation never establishes a result.

**Judge**:
The small, fast calls that run a conversation, made on the phone where possible and by a chain of decision models otherwise: whether Burooj has finished talking, whom he is addressing, whether he is asking for a change, and how long a reply should be.
_Avoid_: router, classifier, decide
