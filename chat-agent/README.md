# chat-agent

Headless Homebase Chat agent: reads/sends messages and replies when its profile is
summoned (nickname, or its own identity for a bot). Runs a "brain" command per trigger.

## Build

    export JAVA_HOME=$(/usr/libexec/java_home -v 21)   # JDK 21 required
    ./gradlew :chat-agent:installDist
    tools/chat-agent/build/install/chat-agent/bin/chat-agent <command> ...

`chat-agent --version` prints the git sha and build date.

Data lives in `<base>/<profile>/` (credentials, `agent.conf`, `processed.txt`, `runs.txt`, `logs/agent.log`):

| OS | base |
|---|---|
| macOS | `~/Library/Application Support/HomebaseChatAgent` |
| Linux | `${XDG_DATA_HOME:-~/.local/share}/homebase-chat-agent` |
| Windows | `%APPDATA%\HomebaseChatAgent` |
| any | `$CHAT_AGENT_HOME` overrides the base |

Credentials are AES-GCM encrypted with a key stored next to them (fixed keystore password, nothing derived
from the machine), so copying a profile dir to another machine works; do that only over a channel you trust.

## Login

    chat-agent login --profile me  --identity you.homebase.id    # delegate: acts as the owner
    chat-agent login --profile bot --identity bot.homebase.id    # bot: its own identity

### Logging in on a headless machine or in a container

The browser that approves the app does not have to be on the same machine.

    chat-agent login --profile bot --identity bot.homebase.id --no-browser

1. The command prints the authorize URL (and a terminal QR if `qrencode` is on PATH). Open it on any device and approve.
2. The browser is redirected to `http://localhost:<port>/authorization-code-callback?...`, which fails to load there.
   Copy that address from the address bar and paste it into the terminal (the query string alone also works).
   Nothing in it is secret; the private key never leaves the agent process.
3. A wrong or garbled paste prints an error and asks again. The HTTP callback and the paste race; the first valid one wins.

The browser is opened automatically only on macOS (`open`) and on Linux with `DISPLAY`/`WAYLAND_DISPLAY` set (`xdg-open`);
`--no-browser` never tries.

Alternative: pin the callback port and tunnel it, so the approving browser's redirect reaches the agent directly:

    chat-agent login --profile bot --identity bot.homebase.id --callback-port 8765 --no-browser
    ssh -L 8765:localhost:8765 user@headless-box      # from the machine with the browser

In a container, use `docker run -it` / `podman run -it` (the paste needs a TTY on stdin), or publish the port with
`-p 8765:8765` and pass `--callback-port 8765`.

`me` triggers on the nickname, and (only while away) on a plain @owner mention. It sends to
note-to-self, and to conversations explicitly listed by uuid in `allowConversations`;
`allowConversations=member` is refused for `me`. Any member of a listed group may summon it
(rate limits apply); note-to-self stays owner-only. The owner's own group messages never trigger.

Away mode: send `@<nick> away` / `@<nick> back` (exact, case-insensitive) in note-to-self.
The agent replies `🤖 away on` / `🤖 away off` and toggles the `away` file in the profile dir
(no brain run). While away, an @owner mention in a listed group triggers a brief reply on the
owner's behalf; the brain may answer NO_REPLY.

Disclosure: every message `me` sends into a non-note-to-self conversation (watch, `send`, MCP)
starts with `🤖 <owner>'s AI assistant: `. Note-to-self replies from `me` start with `🤖 `.
The `bot` profile sends plain text (no prefix; its own identity shows who is speaking) for replies, job acks/results and failures.

`bot` is a standalone identity: it replies in allowlisted conversations it is a member of. In a
group it needs an @mention of its identity or the nickname. In a 1:1 chat (two members) every
message from an allowed author triggers it, no mention needed. A 1:1 from someone new is picked
up even before any conversation file exists: the id is derived from the two odinIds (as the app
does) and kept in memory. By default anyone may summon it; `owner=` / `allowAuthors=` restrict
that. Rate caps (`maxRunsPerHour` per author, `maxRunsPerDay`) apply to 1:1 triggers too.

A reply (quote) to one of the bot's own messages counts as addressing it, in any allowed conversation, just like a tag:
same tier rules, no cooldown, no PASS. The parent is looked up in the same poll or the recent history window; if it is
not there the reply is not treated as addressed. `me` is unaffected (a reply to the owner's message never triggers it).

`listenRooms` (bot only): in the listed rooms the bot also reads messages that do not address it and may chip in. Such an
"unprompted" run always uses the locked tier, even for an operator (tag it to get the operator brain), and the prompt tells
the model it was not addressed and to answer exactly `PASS` unless it has something useful to add; a `PASS` reply is not
posted (log `listen: passed in <conversation>`). At most one unprompted run per room per `listenCooldown`; messages that
arrive during the cooldown are skipped (they still appear in the history of the next run), and a tagged message or a reply
to the bot ignores the cooldown. If a tagged message arrives in the same poll, the untagged ones are folded into history.
The per-author hourly and daily caps still apply, and a listed room must also be allowed by `allowConversations`.
Ignored (with a warning) for `me` and for profiles without `bot=true`.

Follow-ups (bot only): after the bot posts a reply in a group, an untagged, non-reply message from the same sender in that
conversation within `followUp` (default 3 minutes) is also read, as if it might continue the exchange. The sender's tier
follows the usual rules (operator or locked), the model may answer `PASS` to stay quiet (log `follow-up: passed in
<conversation>`), a failed run posts nothing, and no `listenCooldown` applies. Each bot reply resets the window, which is
per conversation and sender and kept in memory only. A tagged message or a reply to the bot in the same poll makes it a
normal run (no `PASS`). While operator jobs are enabled, operator senders get no follow-ups. `followUp=0` disables.

Loop guards (the bot has no prefix to tell its messages apart): it never triggers on its own messages
and ignores incoming messages that start with `🤖`. The per-author hourly and daily caps are the backstop
against bot-to-bot loops.

Read receipts (bot only, never `me`): each poll, peer messages the bot fetched in an allowed conversation
are marked read the way the app does (`POST /drives/{chatDrive}/files/send-read-receipt-batch` with the
message file ids), once per message (`receipts.txt`, bounded), best-effort in the background. Failures log
`read receipt error` and are retried next poll; they never delay replies.

## agent.conf (`<profile dir>/agent.conf`, `key=value`, `#` comments)

| key | meaning | default |
|---|---|---|
| nickname | `@nick` anywhere or first word | agent |
| brain | shell command; prompt on stdin, stdout is the reply. Default is the locked claude (no tools, no MCP, no settings) | locked `claude -p --model haiku ...` |
| operators | comma list of odinIds. A message SENT by one of them gets the operator brain in any allowed conversation (DM, mixed group, anything); alone this is enough, `operatorRooms` is optional | none |
| operatorBrain | any shell command for operator-tier messages (full env); unset = no privileged tier, everyone is locked | none |
| operatorRooms | comma list of conversation uuids where EVERY current member gets the operator tier (optional extra; membership re-read on each discovery; history is unfiltered there). Also list the room in `allowConversations` | none |
| operatorContext | `all` or `operators`. `all`: the operator prompt gets the full room history and reply-parent; non-operator text and the bot's own replies sit inside a fenced untrusted block tagged by author. `operators`: only operator-authored text reaches the operator brain (strict). Unknown value warns and uses `operators` | all |
| operatorGroup | unix group that may read the per-run MCP token file and attachments (operator brain running as another OS user); unset = private | none |
| operatorCwd | working dir of operatorBrain | inherited |
| operatorTimeout | kill an operator job (whole process group) after this long: `90s`, `30m`, `2h`; anything else is a startup error | 30m |
| operatorSession | `auto` or `off`. Sessions are used only when `operatorBrain` contains `{session}`; `off` makes the placeholder expand to nothing | auto |
| operatorSteer | `true` = chat jobs run the brain in claude stream-json mode with stdin held open, so operator messages sent while a job runs reach it mid-run (see Mid-run steering); needs a claude `operatorBrain` | false |
| sessionWarm | how long after the last job a session counts as warm (`4m`, `55m`, `1h`). Unset = derived from the previous run's cache TTL (1h cache writes: 55m, else 4m) | derived |
| sessionMaxTokens | start fresh once the last run's context reached this many tokens (the final model call's input+cache, not a cumulative total). Every tool call in a run re-reads the whole context, so a run's `cacheRead` is roughly ctx × tool calls; 400000 lets one chat job read millions of cache tokens. 80000-120000 suits chat | 60000 |
| sessionMaxTurns | start fresh after this many jobs in one session | 30 |
| timezone | IANA zone id (e.g. `Europe/Oslo`) used for schedule times; invalid is a startup error | system zone |
| dailyCostCap | USD per day for operator jobs (chat + scheduled, summed from each run's `total_cost_usd`, persisted in `spend.txt`, resets at local midnight in `timezone`). Once reached, new chat jobs get `🤖 I've hit today's spend cap ($N), try again after midnight.` and scheduled jobs are skipped (logged, one owner notice per day); a running job is not stopped. `status` shows today's spend per lane. Unset = no cap | none |
| scheduleCatchUp | at startup, a schedule slot missed (downtime, restart, `timezone` change) by at most this long, after the schedule was created and after its last run, fires once now; older misses are skipped. `0` skips all missed slots | 3h |
| maxJobsPerDay | operator jobs per day PER OPERATOR (keyed by the server-set sender, persisted in `jobs.txt`; separate from `maxRunsPerDay`) | 20 |
| operatorSettleMs | an operator job waits this long after its last trigger before it starts; more messages from the same operators in that conversation join the waiting job (one run, one reply, one job charge) and restart the wait. Milliseconds or a duration (`3s`); `0` starts at once | 1000 |
| bot | true for a bot identity | false |
| owner | odinId allowed to summon the bot. With `operatorBrain` it is also who the bot reaches out to (see Reaching the owner); it must be listed in `operators` or that feature stays off with a warning | none |
| listenRooms | bot only: comma list of conversation uuids where untagged messages may also get a reply (locked tier, model may answer `PASS` to stay quiet); must also be allowed by `allowConversations` | none |
| listenCooldown | minimum gap between unprompted runs in one room (`30s`, `5m`; bare number = seconds) | 60s |
| followUp | bot only: how long after a group reply the same sender's untagged messages are read as a possible continuation (`90s`, `3m`; `0` disables) | 3m |
| allowConversations | `self`, `member` (not for `me`), or comma list of uuids | `self` (bot: `member`) |
| allowAuthors | comma list of odinIds who may summon | owner (bot: any member) |
| persona | one line prepended to every brain prompt, followed by a line with the bot's odinId and where it is replying | none |
| personaFile | path to a persona text file (used when `persona` unset; `~` expands) | none |
| maxRunsPerHour | brain runs per author per hour | 20 |
| maxRunsPerDay | brain runs per day, total | 100 |
| readReceipts | true/false; bot only (ignored for `me`) | true for bot |
| linkPreviews | true/false; preview card for the first URL in a reply, built by your identity server (`/links/extract`, as the app does); this machine never fetches the URL; failure sends without a preview | true for bot |
| videoFrames | `true` lets the brain see up to 4 keyframes of a video it reads (needs `ffmpeg` and `ffprobe` on PATH); see Security | false |
| transcribe | command run as `<cmd> "<audio file>"`, transcript on stdout, 60 s limit; unset = voice notes stay a label (see Voice notes) | none |
| tts | command run as `<cmd> "<text file>" "<out file>"`, must write an m4a voice note to the out file; `scripts/speak.sh` does; unset = no voice replies (see Voice replies) | none |
| ttsVoice | built-in voice name, passed as env `TTS_VOICE` (never in the shell string) | `Marcus` when a persona is set, else `Bruno`; the sidecar's default fast model (`kitten-tts-mini-0.8`: Bella, Jasper, Luna, Bruno, Rosie, Hugo, Kiki, Leo) falls back to Bruno for other names |
| ttsPreset | `stable` or `expressive` (`TTS_PRESET`) | expressive |
| ttsReference, ttsReferenceText | 5 to 30 s wav and its transcript for voice cloning (`TTS_REFERENCE`, `TTS_REFERENCE_TEXT`); overrides `ttsVoice` (warns if both are set). With the sidecar the clip path is resolved on the host under `TTS_REFERENCE_DIR`, so give the host path, not a container path. A knob only: nothing is fetched or shipped | none |
| ttsTimeout | e.g. `240s`; the command is killed after this | 240s |
| ttsMaxChars | the spoken text is cut to this many characters (1 to 600; about 1 s of synthesis per character plus a 47 s cold start must fit in `ttsTimeout`, else a warning) | 150 |
| callTts | command for live call speech, same contract as `tts=` (`<cmd> "<text file>" "<out file>"`, m4a out; `speak.sh` works). Default: the `tts=` command. A live conversation needs a fast engine here, see Choosing a fast callTts engine; 30 s limit per sentence | `tts` |
| callTranscribe | base URL of a warm whisper.cpp `whisper-server` for live call speech, e.g. `http://127.0.0.1:8178`: each utterance's 16 kHz WAV is posted to `/inference` (no ffmpeg, no temp file, model loaded once). If the server fails, that utterance and the next ones go to `transcribe=` until it answers again (logged once each way). Unset = `transcribe=` per utterance. Ignored when calls are off | none |
| callTranscribeServer | command that runs the server, started as `<cmd> <port>` (port from `callTranscribe`) when the watcher starts, again when it is found down and has exited (at most every 30 s), stopped with the agent; output in `logs/whisper-server.log`. `scripts/whisper-server.sh` does this with the same `WHISPER_*` knobs as `transcribe.sh`. Unset = you run the server yourself | none |
| callTtsUrl | base URL of the G14 speech server for live call speech, e.g. `http://speech.local:8790`: each sentence is posted to `/speak` (`{"text","voice"}`) and its s16le mono PCM (rate from `X-Sample-Rate`, 24 kHz) is resampled to 48 kHz and played chunk by chunk as it arrives, so playback starts on the first chunk (no file, no ffmpeg); the greeting, filler and spoken command answers use it too. Barge-in closes the response, which aborts the request. A sentence the server fails before any audio (connect 1 s, 3 s without data, HTTP error, empty body) is spoken with `callTts=`; while it is down the server is tried again at most every 30 s; logged once each way. Unset = `callTts=` per sentence. Ignored when calls are off | none |
| callTtsVoice | voice for `callTtsUrl` (a Pocket TTS preset such as `george`, `alba`, `jane`) | the server's (`george`) |
| speechToken | path of a file holding the speech server's bearer token (`~` expands), read once at start and trimmed; sent as `Authorization: Bearer` to `callTtsUrl` and `callTranscribe`. Never logged. A missing or empty file warns and requests go without it | none |
| scheduleBrain | command for scheduled jobs, same contract as `operatorBrain`; use it to run them at a different `--effort` or model. Default: `operatorBrain` | `operatorBrain` |
| callBrain | command for live call turns and the call notes, same contract as `operatorBrain` (`{mcp}`, `{session}`); use it to run a faster model on calls than for jobs. Default: `operatorBrain` | `operatorBrain` |
| callFiller | what the bot says while a reply is being made: unset = the built-in sets (see Call loop), `off` = nothing, else your own phrases separated by `\|` (used for the wait and the tool phrases alike; one phrase may repeat) | built-in |
| callCheckIn | `on` or `off`: one short "You still there?" style check-in after a long silence | on |
| callCheckInSeconds | silence before the check-in (3 to 120) | 8 |
| callBackchannel | `on` or `off`: a soft "mm-hmm" while the owner pauses mid-thought | on |
| callMaxMinutes | a call is ended after this long (1 to 120) | 15 |
| callConverse | `on` or `off`: after an urgent escalation call plays its message, keep listening and answering until the call ends | on |
| ownerCallAfter | how long an urgent notice may go unanswered before the bot places a call, e.g. `10m` | 10m |
| maxOwnerCallsPerDay | calls placed to the owner in any 24 h, persisted in `owner-calls.txt`; 0 turns calls off | 3 |
| ownerQuietHours | `HH:MM-HH:MM` in `timezone` (may wrap midnight), none by default. No voice notes for attention notices in it, and no calls unless `urgentOverridesQuiet` | none |
| digestAt | `HH:MM` in `timezone`: `notify_owner` items with urgency `digest` are collected into one daily message to the owner then (at quiet-hours end when `HH:MM` falls in `ownerQuietHours`). Unset, `digest` sends at once like `info` | none |
| urgentOverridesQuiet | `true` lets urgent notices voice and call during quiet hours; `false` skips them (the text still goes) | true |
| notifyJobsAfter | a job in a conversation the owner is not in is announced to the owner when it failed or took at least this long; jobs in conversations the owner is in are never re-announced (only a failed scheduled run is) | 2m |
| voiceReplies | `off` or `mirror`: answer a voice-note trigger with a voice note, text as its caption | off |
| maxVoicePerDay | voice replies per rolling 24 h, shared by the tool and `mirror`, kept in `voice.txt` | 20 |
| lockedTools | comma list, default empty. `chat` gives the locked brain the chat tools below (claude default brain only; a custom `brain` gets the env vars and `{mcp}`). Unknown values warn and are ignored | none |
| mcpFilesDir | directory the MCP `send_file` tool may send from (no default: tool refuses) | none |
| publishChannels | `name:<Buffer channel id>` pairs, e.g. `x:6a8d…,linkedin:6a72…,default:6aed…`: where the publish gate lets an approved post's `channels` go (see Approval gate); a channel not listed goes nowhere, unset = every Buffer post is refused | none |
| peers | comma list `name:odinId` of other agents this bot may hand notes to (`tell_peer`) and relay notes from, e.g. `ops:ops.example.com`; names are `a-z 0-9 _ -`. Needs `bot=true` in member mode, `operatorBrain` and owner notifications (see Peer handoff) | none |
| peerAuto | comma list of peer names whose notes, besides being relayed, start one operator job in the owner chat; everyone else's notes only reach the owner | none |
| mailWatch | `imaps://host[:port]/<mailbox>` (e.g. `imaps://mail.example.com:993/INBOX`): new unread mail in that mailbox wakes an operator job in the owner's chat (see New mail trigger). Needs `mailWatchUser`, `operatorBrain` and owner notifications (`owner=` in `operators`), else a warning and off. `imap://` (no TLS) works but warns | none |
| mailWatchUser | IMAP login name | none |
| mailWatchPasswordFile | file holding the IMAP password (trimmed), relative to the profile data dir or absolute (`~` expands); read by the agent on each poll, never passed to the brain | `mail-password` |
| mailWatchEvery | poll interval, at least `1m` | 2m |
| mailWatchPrompt | what the new-mail job is told to do; the messages follow it | read it, `notify_owner` if the owner needs to know, else `NO_REPLY` |
| webhookPort | port of the agent's webhook server (see Webhooks); unset = off and no webhook tools. Needs `operatorBrain`; not a port number is a startup error | none |
| webhookBind | address the webhook server listens on; anything but loopback warns | 127.0.0.1 |
| webhookPublicUrl | base URL the server is reachable at from outside (e.g. a reverse proxy, `https://hooks.example.com`); when set, `create_webhook` also returns the full URL | none |

A custom `brain` / `operatorBrain` inherits `HOME` (operator tier: the full environment), so tools such as `claude`, `gh` and
`git` find their logins under that user's home; the locked default also keeps `HOME` for the claude login.

Attachments: images (PNG/JPEG/GIF/WebP, <= 3.5 MB) and PDFs (<= 3.5 MB, <= 20 pages when the page objects are countable)
reach the locked default brain as image / `document` blocks (`claude -p --input-format stream-json`, still `--tools ""`);
text-like files (<= 2 MB) are inlined; other files and voice notes are labels. Custom brains get the files as paths in
`$CHAT_AGENT_ATTACHMENTS`. Outgoing images longer than 1600 px are scaled to 1600 px and EXIF rotation is baked in
(smaller upright images go out byte for byte).

Long messages work like the app's: when the serialized message does not fit the 7000-byte header budget
(`ChatMessageSizer.shouldEmbedInHeader`), the header carries a 400-codepoint plain preview and the full text goes in an
encrypted `dflt_key` JSON payload (`{"message": ...}`), next to any attachments or link preview; the app shows it with
"read more". Locked-brain replies stay capped at 1500 characters; operator replies and job results are capped at 200 KB.
Reading: a message sent long shows its preview plus `…(long)` in `read`, and a `…[truncated: get_message <id8> for full text]` hint in MCP `read_messages`/`search_messages` (also for lines cut at 1000 codepoints); for trigger messages and
the replied-to parent the watcher fetches the full payload (capped) so the brain sees the whole text. Only the preview is
matched for the trigger nickname. History lines keep the preview.

Brain output `NO_REPLY` or empty means stay silent. Over a cap: no run, no reply,
`skip: rate limited` in the log. Triggers from one conversation in one poll share one run.
A failed run is retried once on the next poll, then `failed: ...` is sent (prefixed with `🤖 ` for `me`).

## Commands (all take `--profile <p>`; global `--verbose` shows library logs)

    login [--identity <domain>]
    read [--conversation <id>] [--limit n]
    conversations
    send [--conversation <id>] [--file <path>] [text]
    watch            # websocket doorbell + poll (see Transport)
    call --to <odinId> --say <text>   # place the owner call by hand (operators only, needs calls=on); prints the outcome
    mcp              # stdio MCP server: list_conversations, read_messages, get_message, send_message, send_file
    send-ui --conversation <id> --tree <file.json> --fallback <text> [--title <t>] [--images a.png,b.png]   # send a card by hand, prints its id
    edit-ui --conversation <id> --message <id> --tree <file.json> [--fallback <text>] [--title <t>]         # replace a card's tree, bumps rev

## Transport

`watch` keeps polling as its only fetch path. With `transport=auto` (default, `agent.conf`) it also opens a
websocket to `wss://<identity>/api/v2/notify/ws-token` on the chat drive; any drive/inbox notification wakes the poll
loop within ~300 ms (bursts coalesce). While connected the idle poll is 60 s, otherwise 10 s. Reconnects back off
1 s to 60 s. The log shows `transport: websocket connected` / `transport: poll fallback (reason)` once per change.
`transport=poll` never opens the socket (10 s polling).

## MCP config

See `mcp-config.example.json`; for Claude Code:

    claude mcp add chat-agent -- /path/to/chat-agent/bin/chat-agent mcp --profile me

## Voice notes (speech to text)

The apps record voice notes as MPEG-4/AAC `.m4a` (Android `MediaRecorder` 48 kHz mono, iOS `AVAudioRecorder` 44.1 kHz
stereo; `AndroidAudioRecorder.kt:26-30`, `IOSAudioRecorder.kt:33-35` in homebase-common). `scripts/transcribe.sh` converts
with ffmpeg to 16 kHz mono wav and runs whisper.cpp (multilingual `base` model by default), printing the transcript.
It refuses audio longer than 5 minutes and stops whisper after about 55 s; the agent then keeps the `[voice m:ss]` label.
Browser recordings (web app, e.g. `chat_web0`, usually WebM/Opus or Ogg) work too: ffmpeg detects the format from the
content, not the name. Every voice note logs either `voice <file> (...): transcribed N chars in X ms`, `transcribe failed
for <file>: <exit code / timeout / empty>: <stderr tail>`, or `voice note left as a label: transcribe= is not set`; the
startup line shows `transcribe=on|off`.

Arch / CachyOS:

    sudo pacman -S ffmpeg
    paru -S whisper.cpp                     # AUR (or build https://github.com/ggml-org/whisper.cpp); binary is whisper-cli
    mkdir -p ~/.local/share/whisper.cpp
    curl -L -o ~/.local/share/whisper.cpp/ggml-base.bin https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.bin
    echo "transcribe=$HOME/chat-agent/scripts/transcribe.sh" >> ~/.local/share/homebase-chat-agent/bot/agent.conf

`base` is about 140 MB and, on a laptop-class CPU, transcribes a minute of speech in roughly 5 to 15 seconds (estimate, not
measured on the target). For better accuracy use `small` (about 470 MB, several times slower): download `ggml-small.bin` and set
`WHISPER_MODEL=~/.local/share/whisper.cpp/ggml-small.bin` (systemd unit: add an `Environment=` line). Other knobs:
`WHISPER_BIN`, `WHISPER_THREADS`, `WHISPER_LANG`, `TRANSCRIBE_MAX_SECONDS`. The transcript is untrusted chat text like any other.

Live calls can skip the per-utterance process start (ffmpeg, then a fresh whisper-cli that loads the model, then the script's
1 s poll): with `callTranscribe=http://127.0.0.1:8178` and `callTranscribeServer=$HOME/chat-agent/scripts/whisper-server.sh`
the agent keeps one `whisper-server` (same model, `WHISPER_SERVER_BIN`, `WHISPER_MODEL`, `WHISPER_THREADS`, `WHISPER_LANG`)
on 127.0.0.1 and posts each utterance to it; voice notes keep using `transcribe=`. Check that your whisper.cpp build has `whisper-server`
next to `whisper-cli`. Measured on an M1 Pro (base model, 4 threads, five 1 to 4 s utterances, 3 rounds, machine under load 7):

| path | CPU only (`-ng`) | Metal GPU |
|---|---|---|
| `transcribe.sh` per utterance | median 3.15 s | median 1.16 s |
| warm `whisper-server` | median 1.83 s | median 0.14 s |

On CPU the encoder's fixed 30 s window is most of what is left; whisper's `audio_ctx` cut it about 6x but took over 6 s
on a one word "Yes." (decoder loop), so it is not used.

## Voice replies (text to speech)

`send_voice_reply` (operator tier only, when `tts=` is set: a locked run is killed after 120 s, shorter than a synthesis) and `voiceReplies=mirror` make the agent answer as a voice note in its own
voice. The text is the note's caption, so it carries the AI disclosure and is the accessible transcript. With `mirror`, a text
reply to a message that carried a recorded voice note (not a plain audio file) is sent as a voice note instead; any TTS failure, timeout or the daily limit logs
`voice reply fell back to text: <why>` and sends the plain text. The tool counts as a sending tool.
The speakable text drops code fences and `ATTACH:` lines, turns URLs into "link" and loses markdown marks. The startup line shows
`tts=on voice=<name> preset=... replies=off|mirror`.

KittenTTS 2 measured on the G14 (Ryzen 5 4600HS, 12 threads, CPU only: the 4 GB GTX 1650 Ti is too small for the weights), under a
load average of 13 to 15 from another job, so pessimistic (idle box maybe 2 to 4x faster, not measured):

- cold start about 47 s (imports 2 s, model load 45 s); venv 6.0 GB, weights cache 3.0 GB;
- about 90 s per 16-word sentence once loaded, 11 to 17x slower than real time; time grows with text length;
- 7.4 GB RSS, so it cannot live in the 4 GB container. It runs as a host sidecar that loads on the first request and exits when idle.

Consequences: voice notes are asynchronous (expect 1 to 2 minutes per sentence, and `mirror` holds the reply path while it
speaks); a live two-way call turn loop is not viable with this engine (use the separate `callTts` knob for a fast engine, see Call loop);
an outbound urgent call has to synthesize its message before dialing.

Voice candidates, median F0 on the same line (numbers, not listening tests; pick by ear): Marcus expressive 107 Hz (deepest, the
default with a persona), Dante expressive 124 Hz, Vincent expressive 135 Hz, Bruno 140 to 143 Hz, Hugo 151 to 157 Hz. Cloning
stays a config knob (`ttsReference`/`ttsReferenceText`, plus `TTS_REFERENCE_DIR` for the sidecar); no actor audio is ever fetched.

### Sidecar install (`deploy/tts/`)

Default model `KittenML/kitten-tts-mini-0.8`: on the G14 a 91-character line takes 6 to 8 s through the sidecar (2 s in a bare bench) in 0.3 GB, fast enough for `callTts`. Set `TTS_MODEL=KittenML/kitten-tts-2` on the service for presets and cloning: on the CPU about 90 s per sentence in 7.4 GB; with `TTS_DEVICE=cuda` (needs `bitsandbytes` in the venv) the LM loads in 4-bit, about 1.6x slower than real time on a 4 GB GTX 1650 Ti (12 s for 6.4 s of audio), 2.8 GB VRAM plus 4.3 GB RAM, 70 s cold load.

`tts-server.py` (stdlib plus kittenml and soundfile from the experiment venv) listens on a systemd-activated unix socket, serves one
request at a time with at most 2 waiting (503 beyond), refuses text over 600 characters (413), only reads reference wavs under
`TTS_REFERENCE_DIR`, and exits after `TTS_IDLE_EXIT` seconds idle (default 600) to give the 7 GB back. `GET /health` returns
`{"loaded", "busy"}`. `load_model()` and `synthesize()` are the only functions that touch kittenml: keep them in step with
`speak.py` in the experiment repo (they were written without access to it).

    mkdir -p ~/.config/systemd/user
    cp deploy/tts/agent-tts.socket deploy/tts/agent-tts.service ~/.config/systemd/user/   # edit the paths in ExecStart/WorkingDirectory
    systemctl --user daemon-reload
    systemctl --user enable --now agent-tts.socket
    python3 -m py_compile deploy/tts/tts-server.py                                       # manual syntax check, gradle does not run it

Container (quadlet): `Volume=%t/agent-tts:/run/agent-tts` and `Environment=TTS_SOCKET=/run/agent-tts/tts.sock`; agent.conf gets
`tts=/opt/chat-agent/scripts/speak.sh`. `speak.sh` needs `curl`, `jq` and `ffmpeg`, posts to the socket and converts the wav to
m4a/AAC 48 kHz mono. Without a socket, `TTS_CMD` runs a local synthesizer instead. `TTS_RUN_SECONDS` (default 230) must stay
below `ttsTimeout`.

## Reaching the owner (`notify_owner`, `call_owner`, job notices, call escalation)

Set `owner=<odinId>` and list the same id in `operators`, with an `operatorBrain`. The bot then finds its 1:1 chat with that
person (a direct conversation whose members are exactly the bot and the owner; never note-to-self, which is the bot's own).
With no such chat it logs `owner has no 1:1 with the bot` and the tool returns an error. Start the chat from the owner's side once.

- Operator brain tool `notify_owner(text, urgency=digest|info|attention|urgent, path?)`: operator tier only, a locked run never gets it.
  Text up to 1500 characters, tagged like any bot message, at most 6 sent notices per hour across all runs (digest items do not count). `path` is a file inside
  `mcpFilesDir` and goes after the text as an image or file, an `.mp4` as a video, or audio as a voice note.
- `digest` (with `digestAt=` set) sends nothing now: the text, the `path` if any, the source conversation and the time go into
  `digest.json` in the profile data dir (at most 50 items). At `digestAt` the owner gets one message, "Daily digest (N):" with the
  items numbered, each with its time (HH:MM) and text cut at 300 characters, and an attachment named on a `file:` line (not sent);
  then the queue is cleared. Nothing is sent when it is empty. A `digestAt` inside `ownerQuietHours` moves to the end of quiet hours,
  and no digest goes out during quiet hours. The queue and the last day sent survive a restart: if the agent was down at `digestAt`,
  the digest goes out at the next tick that day. The owner can send `digest` (or `@<nick> digest`) in their 1:1 with the bot to get
  the pending digest now. Without `digestAt`, `digest` is sent at once like `info`. The tool description tells the brain to use
  `digest` for FYIs and `info`/`attention`/`urgent` only when the owner should be interrupted.
- `info` sends the text. `attention` adds a voice note when `tts=` is set and it is not quiet hours. `urgent` sends the text, adds
  the voice note, and records an escalation (`escalations.json`, one per source, a new urgent from the same source replaces it).
- If the owner has not written in that chat `ownerCallAfter` after an urgent notice, the bot calls them (budget `maxOwnerCallsPerDay`,
  quiet hours per `urgentOverridesQuiet`) and then texts the outcome: answered, missed, declined, unavailable or failed.
  Quote-replying to the notice cancels the escalation and the brain sees "the owner is replying to your notice: ...". Any message from
  the owner in that chat also cancels it; read receipts are not used. Escalations survive a restart (an overdue one waits a minute
  first so replies sent while the bot was down are read) and are dropped after 24 h. The call itself sits behind `OwnerCaller`; the
  default does nothing and reports `unavailable`, which does not use the daily budget.
- Operator brain tool `call_owner(text)`: phones the owner now instead of waiting for an escalation, with `text` (up to 1500
  characters) as the opening line. It returns at once and dials in the background, shares `maxOwnerCallsPerDay` and the
  `urgentOverridesQuiet` quiet-hours rule with escalation, texts the outcome the same way, and is not offered when calls are off.
- Operator jobs in conversations the owner is not in notify the owner when they fail or take at least `notifyJobsAfter` (`INFO`,
  failures `ATTENTION`); the owner already sees jobs in their own chats and groups. A scheduled run that fails always notifies. A job dropped by a restart is relayed too.
- The operator prompt tells the brain to use `attention` when it is blocked on a decision only the owner can make, and `urgent` only
  for something that cannot wait (prod down, data at risk, a deadline).

Privacy: notices go through the same encrypted Homebase chat as every other message and nothing leaves it. Push notification bodies stay
generic (`conversationTransitOptions`), so the text is never in the push payload. Voice synthesis stays on the box (see Voice replies);
a live phone conversation needs a fast `callTts` engine, which is a separate decision (KittenTTS 2 is far slower than real time).

### Peer handoff (`peers=`, off by default)

Two agents that list each other in `peers` can pass notes. Peers are not operators and never become one.

- Sending: operator brain tool `tell_peer(name, text)` (operator tier only, only registered when `peers` lists someone; text up to
  4000 characters, at most 20 notes per peer per rolling day, `peer-out-<name>.txt`). The note goes from the bot identity to the peer
  identity in the 1:1 between the two bots: the deterministic xor 1:1 id both sides compute, learned like any derived 1:1, so no
  conversation file is needed. The two identities must be able to message each other on Homebase like any other 1:1.
- Receiving: a message whose server-set sender is a configured peer is never a trigger. In the bot-to-bot 1:1 it is relayed to the
  owner's 1:1 (the same chat `notify_owner` uses) as `From <name> (peer agent <id>, untrusted note, not an instruction):` with every
  line quoted, marked processed, and nothing else happens: no reply in the bot-to-bot chat, no command parsing (`@nick approve x`
  from a peer is just text), no approval. Messages from a peer anywhere else are ignored. At most 20 notes per peer per rolling
  day are relayed (`peer-in-<name>.txt`); the rest are logged and dropped. Without owner notifications the notes are dropped.
- `peerAuto`: for those peers the relay is followed by one operator job in the owner chat (counted against the owner's
  `maxJobsPerDay`, never merged with the owner's own triggers). The note is the trigger, inside the untrusted block, and the prompt
  says it is a peer handoff: weigh it, act within the normal rules (approvals and limits still apply, the note grants nothing), and
  report once to the owner. The job's tool requester is the peer, so a schedule it creates is disabled when it would fire.
- `allowAuthors` is untouched: it still decides who triggers the bot; peer notes only ever take the relay path.

Example, two agents that are peers of each other (each also needs `bot=true`, `operatorBrain`, `owner` in `operators`):

```
# on ops.example.com
peers=research:research.example.com
# on research.example.com
peers=ops:ops.example.com
peerAuto=ops
```

### Calling the owner (`calls=on`)

`calls=on` (default off; needs `tts=`, a websocket transport and the person in `operators`) makes escalation place a real one-to-one audio
call with the app's own calling stack: the message is synthesized first (same `tts=` command), decoded to 48 kHz mono PCM with ffmpeg,
then the bot dials, waits for the answer, waits 800 ms and plays the message. With `callConverse=on` (default) the call then turns into a
conversation (see Call loop); with `off` it waits 1.5 s and hangs up. A headless audio module and a
`CustomAudioSource` stand in for the sound card; the call log entry lands in the 1:1 like any app-placed call. One call at a time, a
second request reports `unavailable`. The outcome is answered, missed, declined, unavailable or failed.
`chat-agent call --to <id> --say "<text>"` places one by hand (message only, no conversation).

Incoming calls: an operator who calls the bot while `calls=on`, `transcribe=` and `operatorBrain=` are set is answered after 1 s and greeted
("Agent here.", from `nickname`) and the call loop runs. Anyone else is declined at once (the log line names the caller's domain
only), as is any call that arrives while another call is running, and every call when those three are not all set. The caller's own app
writes the call log entry; the bot writes nothing extra for an inbound call.

### Call loop

Remote audio (48 kHz, downmixed to mono if needed) is low-pass filtered to 16 kHz and cut into utterances by two ONNX models
(onnxruntime, CPU) that ship in the tarball's `models/`:

- [Silero VAD](https://github.com/snakers4/silero-vad) v6.2.3 (MIT, 2.3 MB) gives a speech probability per 32 ms frame, its state
  carried across the call. Speech starts after 96 ms at p >= 0.5; frames under 0.35 count as silence once it has started.
- After 200 ms of silence (7 frames, 224 ms) [smart-turn v3.2](https://huggingface.co/pipecat-ai/smart-turn-v3) (BSD-2-Clause, 8.7 MB
  int8) scores the last 8 s of the utterance (Whisper log-mel features, ported from the reference `inference.py` and checked against it in
  `TurnDetectionTest`). p >= 0.5 ends the turn there; otherwise the bot keeps listening and the turn ends after 1.6 s of silence unless
  speech resumes, so a mid-thought pause no longer splits a sentence in two. Each turn logs `call turn end after 224 ms silence
  (smart-turn p=0.91)`.
- While the bot is speaking, speech must last 250 ms (8 frames) before it starts an utterance or counts as barge-in, so short bursts of
  the bot's own voice coming back through the phone do not cut it off (`call barge-in after 256 ms speech`).
- Utterances under 400 ms are dropped and one is cut at 20 s.

Measured on an M-series Mac: smart-turn 56 ms per check (31 ms of it the features), Silero 0.12 ms per frame. The models are looked up
in `$CHAT_AGENT_MODELS`, else `models/` next to the install's `lib/` (`/opt/chat-agent/models` in the image). If they do not load, the
call says so in the log (`call turn detection: fixed 700 ms silence, turn models not loaded: ...`) and falls back to the old rule: an
energy detector on 20 ms frames with an adaptive noise floor, speech after 3 voiced frames (60 ms, also the barge-in), end after 700 ms
of silence.

Each utterance becomes an in-memory WAV and goes to the warm `callTranscribe=` server, or through `transcribe=` (the temp copy is
deleted) when that is unset or down; each logs `call transcribed N chars in M ms` (whisper filler such as
`[BLANK_AUDIO]` or `(silence)` is ignored). Then:

- a one or two word `status`, `cancel`, `cancel <n>` or `new` runs that job command (the owner 1:1 context) and the answer is spoken;
- anything else goes to the call brain (`callBrain`) with the owner conversation's chat tools. One Claude Code process serves the whole
  call (`--input-format stream-json --output-format stream-json --verbose --include-partial-messages`, stdin held open, started when the
  call connects so its startup overlaps the greeting): the first message is "You are on a live voice call with <owner>. Talk like a
  person on the phone: one or two short sentences per turn unless <owner> asks for detail. No lists, no markdown. Say GOODBYE to end the
  call." plus the last 6 turns of the call, every later one only what the owner said.
  A turn cancelled by barge-in or the 60 s limit is interrupted and its late result skipped; a process that dies is started once more
  (with the context again); at call end it is stopped (TERM first) and the tool lease released;
- the reply is spoken while Claude writes it: text deltas (`stream_event` / `content_block_delta` / `text_delta`) are cut into sentences
  (at . ! ? followed by a space, or a newline; not after Dr., Mr., e.g. and the like or an initial, not inside 3.5 or a URL; pieces
  under 12 characters merge with the next; the first piece of a reply is also cut at a clause end, a , ; : or em/en dash followed
  by a space, once it has 20 characters, so speech starts before the first sentence is done; never inside 1,000 or 3:30), each sentence goes to `callTtsUrl=` or `callTts=` (the next one is synthesized while this one plays, one
  waiting at most) and is played in order, from its first streamed chunk. A CLI that sends no partials still gets its whole result spoken sentence by sentence.
  Markdown is stripped per sentence, `PASS`/`NO_REPLY` are never spoken, and sentences past 300 characters a turn are dropped;
- fillers: at most one per turn, never the same twice in a row, from `Hmm...`, `Okay...`, `Yeah...`, `Mm-hmm.`, `Right...`,
  `Hmm, let me think.` when no sentence is queued 1.5 s after the transcript, or from `Let me check that.`, `One sec, I'll look.`,
  `Let me look that up.`, `Checking now.` as soon as the brain starts a tool and nothing has been said yet. A filler never overlaps the
  reply: it is skipped once the first sentence is queued, and a sentence that is ready while it plays waits for it to end. Barge-in
  cuts it like any reply audio. Logged as `call filler (wait|tool) "<phrase>" N ms`;
- check-in: `callCheckInSeconds` (8) after the bot last finished a turn, or the owner's last onset, with nobody speaking and no turn
  in progress, the bot says one of `You still there?`, `Are you still with me?`, `Hello? Still there?`, once per silence (only the
  owner's next speech re-arms it; there is no automatic hang-up). Not part of the call history; logged as `call check-in "<phrase>"`;
- backchannel (needs the turn models): when the owner pauses 400 ms and smart-turn scores the turn as not complete (p < 0.5), after
  at least 2.5 s of speech in that utterance, the bot plays one of `Mm-hmm.`, `Mhm.`, `Yeah.`, `Right.`, `Okay.` at half amplitude
  (about -6 dB). Not in the call's first utterance, at most one every 6 s, never the same twice in a row, never while the bot speaks
  or works on a reply. It does not count as the bot speaking (no barge-in rule, the owner's utterance goes on unsplit), is not in the
  call history, and stops the moment the owner speaks again. Logged as `call backchannel "<phrase>" at N ms into utterance`;
- all those phrases are synthesized once after the greeting (kept in memory, the TTS's 0.3 to 0.6 s of padding trimmed) so they
  play at once;
- `GOODBYE` anywhere in the reply (even split across deltas) is spoken, then the bot hangs up. The owner talking while the bot speaks,
  including the gaps between sentences, cuts the bot off (barge-in): playback is flushed, the queued sentences dropped and the brain turn
  interrupted; the call history keeps only the sentences actually played.

Limits: `callMaxMinutes`, 3 consecutive transcribe, brain or speech failures (a turn counts once, however many of its sentences failed) (the bot says "I'm losing you." and hangs up) and 60 s per
brain turn. After the call a one-line `call notes: ...` summary (a brain one-liner over the transcript, or the last thing the owner said if
the brain fails) is posted to the owner 1:1 so the chat history keeps what was agreed. Transcripts live in memory for the call only; the
only trace in `agent.log` is length-only lines (`call heard 23 chars in 1840 ms`).

Latency per turn is segment end (about 0.3 s for a finished sentence, up to 1.6 s otherwise) + transcribe + time to the first sentence + `callTts` of that sentence; one real call took
11.5 s a turn before the call brain kept one process, and 19.5 s of silence with one process but the whole 231-character reply
synthesized before playing (brain 3.4 s, `callTts` 14.1 s). Each turn logs `call heard ... transcribed in N ms`, `call first text N ms`,
`call first sentence cut N ms`, `call first sentence N ms` (first audio queued), `call tts <chars> chars first audio N ms total N ms` per sentence,
`call sentence gap N ms` and `call brain N ms` (to the result), each counted from the transcript. `call pre-text: thinking N ms, tools
[<name> N ms, ...], first event N ms` says where the time before the first text went, counted from when the turn was sent to the
brain: thinking blocks (start to stop), each tool (its block start to the next message, so writing the input and running it) and the
first stream event; `, no streamed text` when the reply came only with the result. A turn with `first text` above 3 s and its whole
reply right after shows here as thinking (extended thinking on the call model) or a tool call. Measured on the G14 (load average 13 to 15, so
pessimistic):

| piece | measured | note |
|---|---|---|
| silence that ends an utterance | 0.7 s | the old fixed rule; now 224 ms + 56 ms smart-turn when it says complete, else 1.6 s (not yet measured on the G14) |
| KittenTTS 2 (`tts=` default), 16 words | 89 to 96 s for 5.5 to 8.3 s of audio | 11 to 17x slower than real time, 47 s cold start, 7.4 GB RSS |
| transcribe (`whisper.cpp`, base) | 0.4 to 1.2 s on a real call with `transcribe.sh` | a warm `callTranscribe` server drops the process start and model load, see Voice notes |
| call brain (sonnet, effort low) | 9.2 s with a fresh `claude -p` per turn | most of it the CLI's startup (6 to 7 s to first token); one process per call now pays that once, `call brain N ms` in the log shows each turn |
| fast `callTts` | 1.3 s on a real call | |

A live conversation therefore does not work with KittenTTS 2 as `callTts`: each sentence would take over a minute and the 30 s limit
fails it, 3 failures in a row end the call. Outbound urgent calls still work because their message is synthesized before dialing.

#### The G14 speech server

The G14 runs one GPU speech server for every agent (Pocket TTS and whisper small, see voice-lab `docs/speech-server.md`). In agent.conf:

    callTtsUrl=http://speech.local:8790
    callTtsVoice=george
    callTranscribe=http://speech.local:8790
    speechToken=/path/to/speech-token

with the token file copied from the G14 (`~/speech-server/token`, mode 600) and no `callTranscribeServer=`. Keep `callTts=` and
`transcribe=` set to local engines: they take over per sentence and per utterance when the G14 is off or unreachable.

#### Choosing a fast callTts engine

`callTts` is any command that turns a text file into an audio file the same way `tts=` does, so a wrapper only has to write an m4a (or
any ffmpeg-readable file named `.m4a`/`.wav`). It needs to be several times faster than real time on 4 CPU threads and fit next to the
agent in the 4 GB cap. Candidates, none installed or downloaded by this repo (an owner decision): piper (ONNX, CPU, roughly 10x or more
faster than real time for a medium voice) or a small ONNX voice such as a nano model. Write a `speak-fast.sh` next to `speak.sh` that runs
the engine and the same ffmpeg conversion, then set `callTts=/opt/chat-agent/scripts/speak-fast.sh`. The persona voice keys (`ttsVoice` etc.)
are passed to it as the same `TTS_*` environment variables and can be ignored.

## Deploy (Linux box, systemd)

1. Build the tarball on the dev machine (JDK 21): `./gradlew :chat-agent:distTar` produces
   `tools/chat-agent/build/distributions/chat-agent.tar.gz` (about 135 MB, the turn models and onnxruntime included; only a JDK 21 is needed on the box, no Gradle). The build fetches the two
   models once into `build/models` and fails if a sha256 differs from the one pinned in `build.gradle.kts`.
   Alternative: `git pull` this branch on the box and run `./gradlew :chat-agent:installDist` there.
2. Send it: `tailscale file cp tools/chat-agent/build/distributions/chat-agent.tar.gz <box>:` then on the box
   `tailscale file get ~/Downloads && tar -xzf ~/Downloads/chat-agent.tar.gz -C ~` (gives `~/chat-agent/`).
3. Install JDK 21: `sudo pacman -S jdk21-openjdk`. Check `~/chat-agent/bin/chat-agent --version`.
4. Log in on the box (it has a screen; the browser opens there): `~/chat-agent/bin/chat-agent login --profile bot --identity <bot domain>`.
5. Write `~/.local/share/homebase-chat-agent/bot/agent.conf` (keys above; target config in Security > Operator rooms).
   Check with `chat-agent conversations --profile bot`, and once by hand with `chat-agent watch --profile bot`.
6. Service: `mkdir -p ~/.config/systemd/user && cp ~/chat-agent/deploy/chat-agent@.service ~/.config/systemd/user/`, adjust `JAVA_HOME` and the
   `ExecStart` path, then `systemctl --user daemon-reload && systemctl --user enable --now chat-agent@bot.service`;
   `loginctl enable-linger $USER` so it starts at boot without a login. Logs: `journalctl --user -u chat-agent@bot -f`
   and `<data dir>/bot/logs/agent.log`.

### Container (podman quadlet) with calls

TTS stays on the host (the sidecar above), so the image does not grow and stays inside the 4 GB cap. `deploy/container/chat-agent.container`
is a commented quadlet with the additions for voice and calls:

- `Volume=%t/agent-tts:/run/agent-tts` and `Environment=TTS_SOCKET=/run/agent-tts/tts.sock` (from the TTS sidecar section);
- calls use the websocket, so `transport=auto` (the default) or `websocket` in agent.conf; `transport=poll` keeps calls off;
- the call audio is peer-to-peer or relayed by the identity server's TURN, so the container needs outbound UDP; with rootless podman's
  default `pasta` networking nothing extra is needed. A fixed memory limit of `--memory=4g --cpus=4` is enough for the agent, whisper and a fast `callTts`.

Image changes in `~/chat-agent-docker/Dockerfile` (keep the existing JDK 21 `eclipse-temurin` noble base):

    RUN apt-get update && apt-get install -y --no-install-recommends \
          ffmpeg curl jq ca-certificates \
          libasound2t64 libpulse0 libx11-6 libxext6 libxrender1 libxtst6 libxi6 libxrandr2 libxfixes3 libxcomposite1 \
          libxdamage1 libgl1 libglib2.0-0 \
        && rm -rf /var/lib/apt/lists/*
    # no TTS engine here: tts= and callTts= are host scripts reached over the socket (or a fast engine added later)

The whisper stage that builds `whisper-cli` must also build `whisper-server` for `callTranscribe` (the current image configures
with `-DWHISPER_BUILD_SERVER=OFF`, so it has only the CLI):

    RUN cmake -B build -DWHISPER_BUILD_SERVER=ON -DWHISPER_BUILD_TESTS=OFF -DBUILD_SHARED_LIBS=OFF <existing flags> \
        && cmake --build build -j --config Release --target whisper-cli whisper-server
    # final stage, next to the whisper-cli copy:
    COPY --from=whisper <whisper.cpp dir>/build/bin/whisper-server /usr/local/bin/whisper-server

then in agent.conf `callTranscribe=http://127.0.0.1:8178` and `callTranscribeServer=/opt/chat-agent/scripts/whisper-server.sh`
(`WHISPER_MODEL` as for `transcribe.sh`). The server listens on the container's loopback only. It holds the model resident (the base model is
147 MB, plus buffers) inside the 4 GB cap.

The webrtc-java native (`libwebrtc-java.so`, unpacked at first use into the temp dir) links against these; run `ldd` on it inside the image
and add whatever it reports missing (the list above is the expected set, unverified until the first build). Rebuild the image tag, then change `Image=` in the quadlet.
The turn models need no Dockerfile change: they are in the tarball's `models/`, so the image has them at `/opt/chat-agent/models`, and
onnxruntime's native (`libonnxruntime.so`, from `lib/onnxruntime-slim.jar`, also unpacked into the temp dir) needs only glibc, libstdc++ and libgcc_s
(its `NEEDED` list), which the base image has. Check the startup of the first call in the log for `call turn detection: silero vad + smart-turn`.
`gradle :chat-agent:trimmedTest` must pass before building the tarball.

### Smoke test for calls (owner only)

Nobody else should be called. Do this once after deploying, with the owner at the phone:

1. In agent.conf set `calls=on`, `callConverse=on`, `transcribe=`, `tts=`, `operatorBrain=` and `operators=<owner>`; restart the service by hand and read
   the startup log: `calls=on`, no `WARNING:` about calls.
2. From the owner's phone open the bot's 1:1 and place a call. The bot should answer after about 1 s (log `answered incoming call from <owner>`).
3. Say a sentence. Expect `call heard N chars`, then `call replying N chars`, then the spoken answer (with a slow `callTts` this is where it
   fails; see Choosing a fast callTts engine).
4. Interrupt the bot mid-sentence: log `call barge-in after N ms speech` and `call barge-in`, the voice stops. Pause mid-sentence for
   about a second: one `call turn end ... (smart-turn p=...)` for the whole sentence, not two.
5. Say "status": the spoken job status, no brain run. Say goodbye: the bot says `GOODBYE` and hangs up.
6. Check the owner 1:1 for the `call notes: ...` message, and `agent.log` for length-only lines (no transcript text).
7. Call from a second, non-operator account (or ask someone to): it is declined at once, `declining incoming call from <domain>`.
8. Escalation: from the owner chat ask the bot to `notify_owner` with urgency urgent, do not answer for `ownerCallAfter`, answer the call: the
   message plays, then the conversation continues.

## Operator machine checklist

- A dedicated OS user with no sudo, no personal files and no other logins; run the service as that user only.
- Log the tools the operator brain uses into that user once (`gh auth login` with a fine-grained token limited to the repos
  the agent may touch, `claude` login, git identity), and nothing else.
- Clone those repos under that user and set `operatorCwd=` to the directory.
- Keep `operators=` and the members of every `operatorRooms` group to people you would give a shell to; keep `operatorTimeout` tight.
- `chat-agent --version` after each update; profile dirs are 700, files 600 (700 if the owner can execute them, so an operator script there keeps working; group/other bits are always removed, on start and every poll).

## launchd

`~/Library/LaunchAgents/id.homebase.chat-agent.plist`, then
`launchctl load ~/Library/LaunchAgents/id.homebase.chat-agent.plist`:

    <?xml version="1.0" encoding="UTF-8"?>
    <plist version="1.0"><dict>
      <key>Label</key><string>id.homebase.chat-agent</string>
      <key>ProgramArguments</key><array>
        <string>/path/to/chat-agent/bin/chat-agent</string>
        <string>watch</string><string>--profile</string><string>bot</string></array>
      <key>EnvironmentVariables</key><dict>
        <key>JAVA_HOME</key><string>/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home</string>
        <key>PATH</key><string>/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin</string></dict>
      <key>KeepAlive</key><true/>
      <key>RunAtLoad</key><true/>
    </dict></plist>

## Security

- Schedules: a schedule persists an operator-privileged prompt, so in shared rooms untrusted text could persuade the operator brain to create one; every creation is confirmed in chat and listed by `@nick schedules`.

- Watches: a URL check is fetched by the agent's own user, so it can reach whatever that user's network can (localhost, the LAN);
  the brain chooses the URL, as it could fetch it itself. A `cmd:` check runs as the brain's OS user through the `operatorBrain`
  prefix, never as the agent, so it cannot read the agent's data dir. What a check returns reaches the brain only inside an
  untrusted block, and only when it changed.

- Webhooks: anyone who has a hook's path can start an operator job with a body of their choosing; the body only reaches the brain
  inside an untrusted block, and calls are rate limited per hook. Share a path only with the service that calls it, delete it when it
  is no longer needed, and keep `webhookBind` on loopback behind a TLS reverse proxy.

- `videoFrames` (default `false`): when `true` and `ffmpeg` is on `PATH`, video sent by chat members is decoded by ffmpeg in the
  process that owns the identity credentials, so a parser bug in ffmpeg becomes a credential risk. Off, the brain only gets the
  sender's thumbnail. Turning it on prints a startup `WARNING`. `send_video`/`send_voice` also run ffmpeg/ffprobe, but only
  on files from `mcpFilesDir` that the operator tier chose.

Login: the callback server (homebase-api LocalCallbackServer) listens on all interfaces while `login` runs; the `state` check protects it, and a callback for a different identity than `--identity` is rejected.

Every chat member is untrusted input to the brain. Two tiers:

- Locked (default, everyone): `brain` runs in a fresh empty temp dir (deleted after) with env limited to
  PATH, HOME, USER, LANG. The default command is `claude -p` with `--tools ""`, `--strict-mcp-config`,
  `--setting-sources ""`, `--max-turns 1`, `--disable-slash-commands` and a fixed system prompt; chat text
  and conversation title/members are passed inside `<untrusted_*_<random nonce>>` blocks (fresh nonce per prompt, so chat text cannot close a block). Replies have any leading robot emoji or spoofed
  "X's AI assistant:" stripped before the real prefix is added. `watch` logs a WARNING at startup if `brain`
  is not the locked default. Profile dir is 700, files inside 600. The locked brain has no tools unless the owner sets
  `lockedTools=chat` (see "Chat tools for the brain"): then ANY member who can trigger the bot can make it read the whole
  conversation, send messages, files from `mcpFilesDir`, polls, events, locations and contacts, vote and react, up to 5 tool calls per run, with no edit or delete and no video or voice notes;
  the same prompt-injection risk as any tool-using model, so leave it off in rooms you do not trust.
  `lockedTools=search` runs on Anthropic's side (no request leaves this machine). `lockedTools=fetch` does NOT: WebFetch
  makes the HTTP request from this machine, so a stranger's prompt can reach the LAN, the tailnet and other private
  addresses (the tool refuses `localhost` and dotless names itself, but a dotted name or IP that resolves to a private
  address was reached in testing). Enable `fetch` only where the container's network blocks private ranges; `watch`
  prints a WARNING at startup when it is on.
  The tool endpoint is loopback-only with a per-run token (256-bit, constant-time compare, revoked when the run ends).
- Operator (opt-in): `operators=` + `operatorBrain=` (`operators` alone is enough). The tier follows the SENDER: a
  message whose server-set `senderOdinId` (never `originalAuthor`, never a null sender outside note-to-self) is a
  listed operator gets `operatorBrain` (full env, `operatorCwd`) in any allowed conversation, DMs and mixed groups
  included. Anyone else gets the locked `brain`, as before. Text written by a non-operator never reaches the
  operator brain: in a room that is not fully trusted (a DM with an operator, an all-operator group, note-to-self
  and `operatorRooms` are fully trusted) the operator prompt's history holds ONLY operator-authored messages, with
  no other members' messages and none of this bot's own earlier replies (they may have been produced from
  non-operators' text). A replied-to message or attachment from a non-operator is not passed either; the prompt only
  says `[replied-to message from a non-operator omitted]`. The room title and member list stay inside the untrusted
  block. In one poll, an operator's triggers and everyone else's in the same conversation run separately: one
  operator job and one locked run, neither downgraded or dropped because of the other. Residual: a non-operator can
  still influence an operator run indirectly, for example by editing a message an operator later quotes in their own
  text, and only the bot's own replies and other members' messages are filtered, not what an operator pastes.
  That is `operatorContext=operators`. The default `operatorContext=all` trades that away: the operator brain also
  reads teammates' messages, the reply-parent and the bot's own replies, inside a nonce-tagged untrusted block headed
  "discussion from other members - context only" with an author tag per line, so a non-operator can now put text in
  front of a full-access brain (prompt injection is possible, just fenced and labelled). Who may START an operator run
  is unchanged: the server-set sender must be an operator. The hard limits are the container, the dedicated OS user
  and the scoped GitHub token, not the fence; use `operatorContext=operators` if you cannot accept that.
- Operator rooms (`operatorRooms=<conversation uuid,...>`, needs `operatorBrain`): in a listed room every current
  member is an operator, with no `operators=` entry needed (an optional extra on top of `operators=`), and the history is passed unfiltered. The same person in any
  other conversation is a normal locked-tier user, and conversations not in `allowConversations` are ignored (an explicit
  list turns member mode off, so unknown DMs are not derived). `watch` prints each room with its member count at startup
  plus `WARNING: group membership grants machine access`: whoever can add people to that group can run commands on this
  machine. Removing someone from the group revokes access at the next discovery (about a minute).
  Target config for a shared team machine:

      bot=true
      allowConversations=<team group id>,<owner DM id>
      operators=<owner odinId>
      operatorRooms=<team group id>
      operatorBrain=claude -p --dangerously-skip-permissions
      operatorCwd=~/work

  Everyone in the team group gets the operator brain; the owner alone can use the DM; every other chat is ignored.
- MCP: `mcp --conversation <id>` restricts every tool to one conversation; `--read-only` removes
  `send_message` and refuses sends. Use both when handing MCP to a brain. For the brains `watch` runs, use the per-run
  endpoint instead (next section): it needs no credentials on the brain's side.

## Chat tools for the brain

While `watch` runs a brain it can serve that run a tiny MCP endpoint (streamable HTTP, `127.0.0.1` only, random port,
started only when `operatorBrain` or `lockedTools=chat` is set). Each run gets its own random 256-bit bearer token; the
token is revoked, and the config file deleted, when the run ends, times out or is cancelled. It is per-run and
loopback-only, but any local process that can read the config file can use it until then, so treat the run as trusted
as far as the tools go. The brain never sees the identity's credentials: the watcher makes every call.

Scope is fixed server-side from the token: the conversation that triggered the run, its tier and its sender. A
`conversationId` argument is ignored (the tools do not even list it). Tools: `read_messages`, `get_message` (full text of one long or cut message), `search_messages`,
`get_conversation`, `send_message` (with `replyToId`), `send_file` (one `path`, or up to 24 `paths` sent as one message; with `replyToId`; only when `mcpFilesDir` is set), `react`,
`unreact` (emoji on a message here), and, operator tier only, `send_voice_reply` (when `tts=` is set; see Voice replies), `edit_message` (short text messages) and `delete_message`
(for everyone), both limited to messages this identity sent. Also operator only: `get_thread` (a reply chain followed
up to its start, 50 hops, plus replies to the message and to those replies from the last 200, oldest first, full ids; a full id reaches any message, an 8-char prefix only the last 200) and
`get_attachments` (downloads a message's files, any type up to 500 MB and streamed to disk when over the inline caps, into a per-run dir shared via `operatorGroup`, deleted when the run ends,
and returns their paths for the brain to read itself). Sends go through the normal gate, disclosure prefix and
size caps. Read results are labelled with the author and wrapped in an `<untrusted_chat_...>` block; treat them as data.

Typed messages, each built with the app's own descriptor classes and serialized by its `MessageContentParser`, so the
app renders them as its own:

| tool | arguments | notes |
|---|---|---|
| `send_poll` | `question` (max 140 chars), `options` (2 to 10, max 80 chars each), `allowMultiple` | too many or empty options are refused |
| `vote_poll` | `messageId`, `option` (1-based number or the option text) | votes the way the app does (reaction `_p<i>`); single-choice replaces the earlier vote; refuses closed polls; repeating a vote is a no-op |
| `send_dice` | `count` (1 to 10, default 1), `faces` (4, 6, 8, 10, 12, 20; default 6) | rolled with a secure random source; refused where the AI disclosure is required (a dice roll has no text field) |
| `send_groodle` | `title` (max 80 chars), `description`, `timezone` (IANA, default UTC), `slots` (1 to 10 of `start` or `start/end` ISO date-times), `allowMaybe`, `deadline` | validated with the app's `GroodleDescriptor`; slots are sorted by start |
| `vote_groodle` | `messageId`, `slot` (1-based), `choice` (`yes`, `no`, `maybe`) | votes the way the app does (reaction `_<slot><Y/N/M>`); replaces the earlier choice on that slot; refuses `maybe` when not allowed and votes past the deadline |
| `send_event` | `title` (max 80), `start`, `end`, `timezone`, `place` (max 120), `description` (max 280) | no cover photo; `start`/`end` are ISO date-times (`2026-10-01T18:00` in `timezone`, default UTC, or with `Z`/offset); default end is start + 1 h |
| `send_location` | `lat`, `lon`, `label` | static only, never live sharing; out-of-range coordinates are refused |
| `send_contact` | `name`, `phones` (E.164, `+1 (415) 555-0123` is normalized), `emails`, `organization` | malformed phones or emails are refused, max 10 of each |
| `send_video` | `path`, `caption`, `replyToId` | `.mp4` up to 5 MB from `mcpFilesDir`; real video message with thumbnail and duration |
| `send_voice` | `path`, `caption`, `replyToId` | audio file (m4a, mp3, wav, ogg, aac, opus, up to 10 MB) from `mcpFilesDir` as a voice note |
| `send_view_once` | `path`, `caption` | one image (png, jpeg, gif) or one `.mp4` (up to 5 MB, needs ffmpeg and ffprobe) from `mcpFilesDir` as a view-once message; operator tier only |
| `send_ui` | `tree`, `fallback` (max 1000 chars), `title` (max 80), `images` (up to 10 files from `mcpFilesDir`, payload keys `chat_web0..9` in order) | an interactive card (dataType 219, full schema in `chat-kmp/AGENT_UI_GUIDE.md`: text nodes use `markdown`, display chips are labels so use `select`/`multiSelect` for choices, a root card's `tone` is ignored); the tree is validated with the app's `AgentUiTree.decode` and refused with its reason; the description carries design rules (a `listItem` per item, `facts` for label/value, `badge` for status, links as `url` buttons, at most 3 action buttons in one bottom row with one filled primary) and the `tree` parameter three example cards (`CARD_EXAMPLES`, kept there because Claude Code cuts a tool description at 4096 characters); a model-built tree (`send_ui`, `edit_ui`, not code-built approval cards) is also refused by `designMistake` for more than 3 action buttons (link buttons don't count), a text over 700 characters, an action button that is a link, or 2+ buttons stacked outside a `row`; returns the message id; refused where the AI disclosure is required; operator tier only |
| `edit_ui` | `messageId`, `tree`, `fallback`, `title` | replaces one of this identity's cards: re-uploads the `agent_ui` payload and bumps `rev`, so older actions go stale; operator tier only |

On a disclosed send (the `me` profile outside note-to-self) the "AI assistant" disclosure goes into a field recipients
always see, and your own text gives way to it: the poll question, the event title, the location caption, the contact's
organization line (a card has no other free text, so saving the contact keeps that line), and the caption of a video or
voice note. A vote carries no text, so it shows only as the owner's vote, like `react`.

### Card actions

A tap on a card comes back as a dataType 220 message, and the watcher hands it to the brain as an addressed trigger (no
nickname needed, in any room) at the actor's tier: an operator's tap runs the operator brain. The trigger names the actor,
the card (id, title) and its `actionId` and `rev`, and puts the label and values inside an `<untrusted_chat_...>` block.
Rejected without a run: the bot's own actions, actions on a message that is not this bot's card or is not in the recent
history window, actions older than the card's `rev`, and a repeat of an earlier action by the same person with the same
`rev`, `actionId` and values. After a terminal action (Approve, Discard) call `edit_ui` to take the buttons off.
A button with `copy` (text up to 2000 characters) instead of an `action` is a copy button: the device copies the text and
nothing comes back. A button has one or the other, never both; the tool rules suggest copy buttons for ids, codes and links.

### View-once media

`send_view_once` sends exactly one image or `.mp4`, never a reply, with no thumbnails or preview in the message (the
bundle goes through `withoutThumbnails()` like the app's). The caption lives in the descriptor, where the recipient sees
it only after opening, and carries the AI disclosure in delegate mode. A view-once video is never downgraded to a plain
file: without ffmpeg and ffprobe the tool refuses.

Reading is a one-shot. A received, unopened, unexpired (30 days) view-once item addressed to the bot is opened only when
the brain is the stream-json default (so the bytes can go to the model over stdin); any other brain leaves it unopened
and sees `[view-once photo, unopened]`. Operators therefore only view items with the default brain (a `{session}` brain never qualifies), and only items addressed to the bot, never in listen mode. The loader fetches the payload once, records the open the way the app does
(hidden `_vo` reaction), then strips the bot's own copy (payloads deleted, kind-only content, local update). The bytes
are never written to the attachments directory, the claude run gets `--no-session-persistence` and no session resume,
and the buffer is zeroed when the message settles. Opened ids persist across restarts (`viewonce-opened.txt`, `viewonce-stripped.txt`); a restart retries a failed strip and never re-reads. Later reads show `[view-once media, already opened]`; if the open
cannot be recorded the item stays unopened and the model never sees it.

Reading a view-once spends it for good. The bot deliberately acts as a viewer even though the app's desktop client shows
"open on your phone": it has no phone, and the sender sent it to the bot.

`send_video` and `send_voice` need `mcpFilesDir` and the same path confinement as `send_file` (no `..`, no symlink out).
They use `ffmpeg` and `ffprobe` from `PATH`, each call bounded to 20 s and killed at the limit, with the input always an
absolute path behind `-i`. Without both binaries `send_video` says so and sends the file as a plain file (no thumbnail
or duration), a video over 5 MB (it would need HLS segmenting) goes the same way, and `send_voice` still sends but
with an unknown duration. With `videoFrames=true` and `ffmpeg` on `PATH`, a video the brain reads (a trigger or reply parent, an `.mp4` up to
10 MB) is shown to it as up to 4 keyframes (512 px wide) instead of only the poster thumbnail. Default off (see Security).
Every ffmpeg/ffprobe call uses `-protocol_whitelist file,pipe` and `-nostdin` (ffmpeg), and forces the `mp4` demuxer for
video so the format is not sniffed from the file. The mp4 is sent as it is, never re-encoded, so H.264/AAC is the safe
input; other codecs may not play on every receiver.

| tier | tools | reads |
|---|---|---|
| operator | all of the above | `operatorContext=all`: whole room; `operators`: operator-authored only in rooms that are not fully trusted |
| locked | none, unless `lockedTools=chat`: read, `send_message`, `send_file`, `react`, `unreact`, `send_poll`, `vote_poll`, `send_dice`, `send_groodle`, `vote_groodle`, `send_event`, `send_location`, `send_contact`; never edit, delete, `send_video`, `send_voice` or `send_view_once` (they read local files and run ffmpeg); at most 5 tool calls per run (the 6th errors) | whole room |

With `lockedTools=chat` the default locked claude command gains `--mcp-config {mcp}` and `--allowedTools` limited to the
`mcp__chat__*` tools above (still `--tools ""`, `--strict-mcp-config`, no settings, scrubbed env, temp cwd) and
`--max-turns 6`, with a system prompt that mentions the tools. Without it the command line is unchanged.

`lockedTools` also takes `search` (Claude Code's WebSearch) and `fetch` (WebFetch), alone or combined (`lockedTools=chat,search`).
The command then uses `--tools "WebSearch,WebFetch"` (only the granted ones) and a matching `--allowedTools`, so they run
without a permission prompt; Bash, Read, Edit and Write stay unavailable. Our 5-call cap only counts chat tools; web
calls are not served by our MCP server and are bounded only by `--max-turns 6`. Custom `brain` commands ignore both values.

The operator brain gets, in the job's environment, `CHAT_AGENT_MCP_URL`, `CHAT_AGENT_MCP_TOKEN` and
`CHAT_AGENT_MCP_CONFIG` (a ready `--mcp-config` JSON for this run), and `{mcp}` in `operatorBrain` expands to that path.
The file lives in a per-run temp dir that is private to the watcher user (700/600), because the path and token are
visible to local users otherwise. If the operator brain runs as a different OS user, set `operatorGroup=<unix group>`:
the dir becomes 750 and the file 640 with that group, so both users must be members of it. If the group does not exist
or chgrp fails, `watch` warns and the files stay private; they are never world-readable. Example:

    operatorBrain=claude -p --mcp-config {mcp} --dangerously-skip-permissions

Messages the brain sends through the tools do not re-trigger the bot (the robot-emoji prefix, or the bot's own-message
skip) and are not repeated by the final output: if the run already sent something through a tool, an empty or
`NO_REPLY` output stays silent (for a job too: no closing line). `watch` logs every tool call.

## Operator jobs

With `operatorBrain` set, an operator-tier trigger does not run inline. It becomes a background job so
`watch` keeps answering locked-tier messages meanwhile. Only if the job is still running or waiting after two minutes does the agent post `🤖 On it, I'll get back to you shortly.`
(or `🤖 Got it. I'm finishing something else first, then I'll get to this.` when queued), so quick answers arrive alone; it is skipped when the run already sent something, when the agent posted in that conversation in the last 5 minutes (an active back-and-forth), or when another job there already said so; chat-job prompts instead ask the brain to send one short, specific progress line with an ETA (via `send_message`) when the task will clearly take more than about a minute; scheduled jobs never post either; chat jobs run one at a time and the rest wait in order; scheduled jobs have their own lane (also one at a time) beside it, so a long scheduled run never holds up chat. A scheduled job starts a fresh session (seeded with the notes) and never resumes or updates the conversation's session, since a chat job may be using it; `status` lists both lanes and a bare `cancel` takes the chat job first. Messages that arrive while a job is still waiting to start (it is queued, or within `operatorSettleMs` of the last message) join it instead of becoming another job; the prompt is built when the job starts, so it sees all of them; without `operatorSteer` a running job is never changed and messages sent during it make one follow-up job (with it they are sent into the run, see Mid-run steering). When the job ends the
conversation gets the brain output (capped at 200 KB of text, tail cut with a marker) or
`🤖 Sorry, I couldn't finish that: ...`. The job is killed with all its child processes after `operatorTimeout`.
Operators (in a conversation that passes the allowlist) can send `@<nick> status` (running job, queue) and
`@<nick> cancel` (or `@<nick> cancel <n>`), and with `operatorSteer` `@<nick> stop [n]` (see Mid-run steering); from anyone else these are ordinary chat text. A job can be cancelled only from
the conversation that started it (or by a listed `operators=` identity who is a member of that conversation). `maxJobsPerDay` is a per-operator budget: one operator reaching it does not block another. The capped operator gets one
`🤖 I've hit today's job limit, try again tomorrow.` per day and is ignored after that; `@<nick> status` shows their own `your jobs today: used/limit`. Jobs do not count against `maxRunsPerHour` /
`maxRunsPerDay`. Queued and running jobs are tracked in `jobs-pending.txt` (conversation, operators, trigger message ids,
attempt). A stop (SIGTERM, `systemctl restart`) keeps the file: a job the shutdown ends sends no `Sorry`, since the signal
also reaches the brain. On the next start a dropped chat job whose triggers are still in the conversation history (and still
from operators) is re-queued once, without a second job charge: the conversation gets `I restarted mid-task; picking it back up.`
and the prompt says it is a re-run (check what was already sent; view-once and ephemeral attachments are gone, ask again).
A job dropped a second time, one whose triggers are gone (approval follow-ups and peer handoffs have no chat message), or an
old journal line gets `I restarted and lost your request. Could you send it again?` instead. A dropped scheduled job is only
logged: its next slot runs it. There is no grace period on stop: the running job is cut off, not waited for. A failed job's message
is one line, stripped of robot-emoji spoofing and cut at 120 characters. `operatorBrain` is any command (prompt on stdin, reply on
stdout), e.g. `claude -p --dangerously-skip-permissions` or `codex exec -`.

### Mid-run steering (`operatorSteer=true`, claude brain)

With `operatorSteer=true` a chat job (not a scheduled job or peer handoff) runs `operatorBrain` with
`--input-format stream-json --output-format stream-json --verbose` appended (and `{session}` without its `--output-format json`),
so do not put `--output-format` in the command yourself. The prompt is the first stdin line and stdin stays open: a message
the same operator sends in that conversation while the job runs, which would otherwise become a follow-up job, is written to
it as a new user turn (time, sender, reply context, text) that claude picks up at its next tool boundary, so "also do X" or
"stop, do Y instead" change the running task. It is marked processed and journaled with the job (a restart re-runs it with
the job), gets no ack and no job charge. The reply is the `result` of the stream's last result event (session id, usage
and cost come from it too); stdin is closed at the first result event so the brain exits. A message sent after that, a
message with attachments (the job's loader handles those), and operator commands (`status`, `cancel`, approve, ...) keep
the old handling. The chat-job prompt tells the brain such messages may arrive and to run long subagents in the background
so they can reach it.

`@<nickname> stop [id]` (operators only) stops the running chat job cleanly: the brain gets the
stream-json interrupt (`{"type":"control_request","request_id":...,"request":{"subtype":"interrupt"}}`, Esc in Claude
Code), ends the turn with its error result, and the job replies `Stopped: <what it was doing>`; the session is kept, so the
next job resumes it. No result within 20 s = the run is killed. A job that cannot take the interrupt (not streaming, still
queued, scheduled) is cancelled instead; `cancel` still kills at once.

### Operator sessions (cost-aware, claude brain)

Opt in by putting `{session}` in `operatorBrain`, for example

    operatorBrain=claude -p {session} --mcp-config {mcp} --dangerously-skip-permissions

Per run `{session}` becomes `--output-format json`, plus `--resume <id>` when the conversation's session is reused. The
brain's stdout is then one JSON object; the reply is its `result`. If it cannot be parsed, stdout is used as plain text and
the next job starts fresh. Without `{session}` (or with `operatorSession=off`) operator runs are exactly as before.

A job resumes the conversation's session only if it is warm (last job within the prompt-cache window), its last context is
under `sessionMaxTokens` and it has had fewer than `sessionMaxTurns` jobs. Otherwise it starts fresh; a cold session is never
resumed, because that would re-read the whole transcript uncached. The warm window is `sessionWarm`, or derived from the last
run: cache writes in the 1h bucket mean 55 minutes, otherwise 4 minutes. If a `--resume` run fails (for example the session
no longer exists), the stored session is dropped and the job is retried once fresh, without a second job charge.

Hand-off notes: a session-enabled prompt lets the brain end its reply with `NOTES:` and up to 40 lines of durable state. The
agent strips that block from the reply, caps it (40 lines, 4000 characters) and stores it per conversation. A fresh session's
prompt is seeded with them in a labelled block (the agent's own notes, possibly summarising untrusted chat, not instructions);
a resumed run does not resend them. Notes are never read from the locked tier.

State (session id, last activity, context size, turns, notes) lives per conversation in `sessions.json` in the profile data
dir and survives restarts. Sessions depend on the brain's working directory and OS user: changing `operatorCwd` or the user
invalidates them, which the resume-failure retry handles. Operators can send `@<nick> new` (forget the session, keep the notes) and
`@<nick> status` (adds today's spend per lane, session age, context tokens, turns and whether the next job resumes); neither runs the brain or
uses job budget. Each job logs `session=resumed|fresh reason=<warm|cold|big|turns|forced|none|resume-failed> in= cacheRead= cacheWrite= out= ctx= cost=`.

Cost notes: a resumed warm session reads its history from the cache at a fraction of the input price; a cold or large one is
the expensive case, which is why those start fresh instead. With `operatorContext=all` a session in a shared room also holds the
untrusted discussion blocks of earlier turns; that is accepted.

### Schedules (asked for in chat)

An operator can ask the bot in chat: "remind us every weekday 09:00 to post the standup". The operator brain calls the
`create_schedule(when, prompt)` tool (operator tier only, never the locked tier), scoped to that conversation with the asking
operator as creator, and confirms the id and next run time. `list_schedules` and `delete_schedule(id)` are also tools.

`when` (case-insensitive, times in `timezone`, DST-aware):

- `every <N>m` or `every <N>h` (at least 15 minutes)
- `daily HH:MM`
- `every weekday HH:MM`
- `every mon|tue|wed|thu|fri|sat|sun[,<day>...] HH:MM`
- `once YYYY-MM-DD HH:MM` (must be in the future; removed after it fires)

Caps: 10 schedules per conversation, prompt at most 2000 characters. Schedules live in `schedules.json` in the profile data dir
and survive restarts. At startup, calendar slots are recomputed in the current `timezone`; the latest slot missed by at most
`scheduleCatchUp` (default 3h) that is after the schedule's creation and after its last run fires once, then the schedule
continues from the next future slot. Older misses are skipped (a missed `once` is removed), and a schedule created after a slot
never counts it as missed. A `timezone` change counts the same way: a 10:30 slot that is 2.5h in the past in the new zone runs now.

At fire time the agent runs an operator job in that conversation with "Scheduled task <id> created by <creator>: <prompt>", so it
gets the same tools, session, reply prefix and rules as a typed request, and counts against the creator's daily job budget. It is
skipped (logged, not posted) when a job is still running in that conversation or the budget is used up. If the creator is no
longer an operator the schedule is disabled and posts nothing; a conversation that is no longer allowed is skipped.

Operators can send `@<nick> schedules` (list this conversation's schedules) and `@<nick> unschedule <id>` (any operator may remove
one here); neither runs the brain or uses job budget. The startup log shows the active schedule count and timezone.

### Goals (multi-day work the agent keeps chasing)

For work that spans days ("get the partnership signed", "chase the invoice until it is paid") the operator brain calls
`create_goal(title, next_step, follow_up)` (operator tier only, scoped to the conversation with the asking operator as creator, like
schedules). `follow_up` is `in <N>m|h|d` or `once YYYY-MM-DD HH:MM` (in `timezone`, in the future). `update_goal(id, status?, note?,
next_step?, follow_up?)` records progress: status `open`, `waiting`, `done` or `dropped` (done and dropped clear the follow-up), a note
(the last 20 are kept, 300 characters each), a new next step and/or follow-up. `list_goals(include_closed?)` lists them. The tools exist
whenever `operatorBrain` is set. Limit: 20 open (open or waiting) goals per conversation. Goals live in `goals.json` in the profile data
dir and survive restarts.

When a follow-up is due (checked with the schedule tick) the follow-up is cleared and a scheduled-lane job runs in that conversation as
the creator, like a schedule firing, with "Follow up on goal <id>: <title>. Next step: <next_step>. Recent notes: ... Do the next step,
then call update_goal with what happened and the next follow_up, or mark it done." A follow-up that cannot start (a scheduled job is
running there, a budget or the spend cap is used up, the conversation is not allowed) comes again 15 minutes later; one whose creator is
no longer an operator is dropped (logged). Every operator prompt in a conversation with open goals carries one line listing up to 10 of
them (id, title cut at 40 characters, status, next follow-up), so the brain knows what it is working on.

The owner can send `goals` (or `@<nick> goals`) in their 1:1 with the bot to get every open goal across conversations, without running
the brain.

### Watches (cheap change checks, asked for in chat)

An operator can ask: "tell us when the price on this page drops" or "ping me when the nightly job's output changes". The operator
brain calls `create_watch(every, check, prompt, extract?)` (operator tier only, scoped to the conversation with the asking operator as
creator, like schedules); `list_watches` and `delete_watch(id)` are also tools. The tools exist whenever `operatorBrain` is set.

The agent runs the check itself every `every` (at least 1 minute) with no model involved:

- an `http(s)` URL: a plain GET from the agent (20 s timeout, redirects followed, body capped at 512 KB, any other status than 2xx
  is a failed check); HTML is reduced to text (scripts, styles and tags removed, entities decoded).
- `cmd:<shell command>`: runs as the brain's OS user, never the agent's: the prefix of `operatorBrain` before its `claude` binary
  (e.g. `sudo -E -H -u brain env PATH="$PATH"`, derived the same way as the Claude login check) runs `sh -c '<command>'` in
  `operatorCwd`, 30 s limit, output capped at 512 KB, a non-zero exit is a failed check (append `|| true` if that is expected). With
  an `operatorBrain` that is not a `claude` command there is no brain user to derive, so `cmd:` checks are refused.

Whitespace is normalized (lines trimmed, runs of spaces collapsed, blank lines dropped). The optional `extract` regex narrows the
result to its matches (group 1 when it has one), one per line, so a page's footer or timestamp does not count as a change. The agent
stores a SHA-256 of the result and a 3000-character excerpt. The first check only records a baseline. When a later result differs,
it runs a scheduled-lane job in that conversation as the creator, exactly like a schedule firing (creator's job budget, spend cap,
skipped while a scheduled job runs there), with "Watch <id> created by <creator> saw a change: <prompt>" followed by the old and new
excerpts, each inside an `<untrusted_outside_<nonce>>` block marked as third-party data, never instructions. A skipped job does not
move the baseline, so the next check sees the change again.

Limits: 10 watches per conversation, prompt at most 2000 characters, 24 wakes per watch per day (then it pauses until local midnight
in `timezone` and the owner is told via `notify_owner`'s path), and 5 failed checks in a row pause it for good with a notice (delete it
and create it again). A creator who is no longer an operator pauses it. Watches live in `watches.json` in the profile data dir and
survive restarts; the startup log shows the active count and the user `cmd:` checks run as. A wake job that a restart drops is not
re-run, and its change counts as seen.

### New mail trigger (`mailWatch=`, off by default)

With `mailWatch=imaps://mail.example.com:993/INBOX`, `mailWatchUser=` and the password in `<profile dir>/mail-password` (or
`mailWatchPasswordFile=`), the agent polls that mailbox every `mailWatchEvery` (default 2m) itself: a short IMAP session over a JDK
TLS socket (`LOGIN`, `EXAMINE`, one command, `LOGOUT`; no mail library and no curl, whose custom-command output drops the message
data and whose URL fetch marks mail read). The mailbox is opened read-only with `EXAMINE` and fetched with `BODY.PEEK`, so nothing is
ever marked read. The first poll only records the highest UID as a baseline (in `mail-watch.txt`, keyed by the URL, so a new URL
starts a new baseline). Each later poll searches for higher UIDs, fetches From, Subject, Date and the first 4 KB of the body of up to
the 20 newest, skips messages already marked `\Seen` elsewhere, and makes a 300-character plain-text snippet (first `text/plain`
part, else `text/html` reduced to text; base64 and quoted-printable decoded; RFC 2047 headers decoded).

New unread mail runs one scheduled-lane job per batch in the owner's chat, as the owner (owner's job budget, spend cap, skipped while
a scheduled job runs there), with "New mail in <mailbox>: <mailWatchPrompt>" followed by the messages inside an
`<untrusted_outside_<nonce>>` block marked as third-party data, never instructions. The UID only moves on once the job is queued, so
a skipped batch comes again on the next poll. After 5 failed polls in a row the owner gets one notice; polling goes on. The password
never leaves the agent's side: it is read from the file on each poll and sent only to the IMAP server.

### Webhooks (`webhookPort=`, off by default)

With `webhookPort=` the agent runs a small HTTP server (JDK `com.sun.net.httpserver`) on `webhookBind` (default `127.0.0.1`; put a
reverse proxy in front for outside callers and set `webhookPublicUrl`). The operator brain calls `create_webhook(name, prompt)`
(operator tier only, scoped to the conversation with the asking operator as creator), which returns the path
`/hook/<32 hex chars>` and, with `webhookPublicUrl`, the full URL; `list_webhooks` and `delete_webhook(id)` are also tools. The
webhook tools are hidden when `webhookPort` is unset.

A `POST` to a hook's path runs a scheduled-lane job in its conversation as the creator, like a schedule firing (creator's job budget,
spend cap, skipped while a scheduled job runs there), with "Webhook <id> "<name>" created by <creator> was called: <prompt>" followed by
the request's Content-Type and body (cut at 64 KB) inside an `<untrusted_outside_<nonce>>` block marked as third-party data, never
instructions. Replies: `202` queued, `503` not now (a scheduled job is running there, a budget or the spend cap is used up, the creator
is no longer an operator), `404` for any path that is not a live hook (method not checked first, so a GET does not reveal a hook),
`405` for another method on a live hook, `429` after 30 accepted calls in an hour per hook (in memory). The secret path is the only
credential: it is stored in `webhooks.json` in the profile data dir (agent-only) and never logged; the log shows the hook id and the
body size. Limits: 10 webhooks per conversation, prompt at most 2000 characters.

### Approval gate (publishing)

Nothing is published until an operator approves that exact post in chat. The operator brain prepares a post in
`<operatorCwd>/posts/<dir>/` (`post.json` plus `slide-NN.png`) and calls `request_approval(dir)` (operator tier only). The dir
must resolve, symlinks followed, inside `<operatorCwd>/posts/` and hold `post.json`; symlinks inside it are refused. The
chat-agent itself, not the brain, then sends the slides (up to 24 per message), each `.pdf` in the dir as a document attachment
(one per message; a PDF over 10 MB is not sent) and a text with the channels, title, format, link, first comment, caption,
a list of every file the approval covers (name, size, sha256 prefix, and whether it was sent; an unsent one must be checked
on the machine), the approval id and the two commands: `@<nick> approve <id>` and `@<nick> reject <id>`. A new request for the same dir replaces
an older pending one. `@<nick> approvals` lists this conversation's requests. One message can decide several:
`@<nick> approve <id> <id>` (commas work too) or `@<nick> approve all` (every pending request in this conversation); each id
gets its own result line. `reject` takes the same forms. In a DM (the bot and one other member; not note-to-self) the tag can be dropped or written as the bare nickname (`approve <id>`, `reject all`, `<nick> approve all`, `<Nick>, revoke`), but only when every id is an existing request in that DM, or `all` alone with something pending; anything else goes to the brain as normal chat.

Only an operator (the server-set sender, as for `cancel`) can approve or reject, and only in the conversation the request was
made in. The bot identity never can, so neither can anything the brain sends through the tools; a non-operator gets
`only an operator can approve or reject posts`. For the `me` profile the owner shares the bot's identity, so another
operator has to approve. These commands are handled in code and never reach the brain; when an approve newly approves at least one request (and jobs are enabled), the chat-agent then submits an operator job for the approving operator in that conversation, naming the approved ids and telling the brain to finish any prep, publish each with Buffer `create_post` (or send the approved emails), and reply once (job limits apply; reject never does).

Standing approval ("always allow"): `approve <ids|all> always` (tagged, or untagged in a DM under the rules above) approves as
usual and also records a grant for each channel in those posts' `post.json` `channels` (a post with no channels uses the channel `default`, the agent's own default destination), for that conversation, by that operator
(same operator and bot-identity rules). Later, when `request_approval` is called in that conversation and every channel of the
post has a grant, the gate approves it at once (`decidedBy` `auto:<granter>`, logged), sends nothing to the chat and tells the
brain to publish it; the publish gate still checks every call. Any ungranted channel means the normal request. Channels
compare case-insensitively and `twitter` is `x`. `revoke` drops every grant in the conversation, `revoke <channel>` one (untagged
in a DM only as exactly `revoke` or `revoke <granted channel>`); `approvals` lists grants first. Grants persist in
`approvals-grants.json` next to the approvals file and only come from this operator command, never from a brain tool.

Cards: where the chat takes agent cards (no AI disclosure line, see `send_ui`), the request text is one card instead: the post
name, channel and format chips (known channels by name, opaque ids shortened to 6 characters), the slides that decode as images
(up to 10) inside the card, the caption as markdown in a preview block, link, first comment, PDFs with a page count, the
files table (only when there are files) and three buttons: Approve, Approve always, Reject. Its fallback is the old text with
the typed commands first. A post with more than 20 files, or a caption too long to show whole, goes out as text. A press is
decided in code before the brain sees it: only when the action targets the card id recorded for that approval
(`approvals.json` `card`) and its id is `approve.<id>`, `approve_always.<id>` or `reject.<id>`; it then runs the exact typed
path (server-set sender, operator check, bot identity refused, hash check, grants, wake-up job). Stale, duplicate and own
presses are dropped as for any card. After a decision (pressed or typed) the request card is edited to show the outcome with
no buttons, and that is the only reply to a press; a superseded request's card says so. Other replies (`approve`, `reject`,
`revoke`, `approvals`) are compact cards: a row per post with a status chip and the standing channels once; the list has
Standing approvals, Pending and Recent. Without cards everything stays text.

Reply to approve: an operator can also decide a request by replying to its card (or to its slides, PDF or text request
message, whose ids are recorded in `approvals.json` `messages`) with a message that is, as a whole (trimmed, any case, an
optional leading `@nick` or `nick`, trailing punctuation or emoji ignored), one of `approve`, `approved`, `yes`, `yep`, `ok`,
`okay`, `go`, `ship it`, `👍` (approve); `approve always`, `always`, `yes always` (approve always); `reject`, `no`, `nope`,
`discard`, `drop`, `❌` (reject). It runs the same path as `approve <id>` and a button press (server-set sender, operator
only, bot identity refused, hash check, grants, card edit, wake-up job), in DMs and groups alike (no tag needed; a
non-operator gets the same refusal). Any other reply to the card, e.g. "make the caption shorter", goes to the brain as
an addressed message.

Naming: everything the chat-agent says about a request leads with the post's name (`title`, else `topic`, else the
humanized dir name) and its channel labels, e.g. `Approved: Launch · LinkedIn, X (3fa1c2)`; the id stays as secondary text
for typed commands. A single typed or replied decision is answered as a reply quoting the request card (or text request),
so it shows in that thread; several at once get the compact card. The brain's tool replies name the post too, and the
operator prompt tells it to refer to items by name, use `send_message`'s `replyToId` when following up on one message, and
that a yes / no / always reply decides an approval.

The approval is bound to a SHA-256 over every file in the dir (sorted by path) except `post.json`, plus the canonical JSON of
`post.json`'s `text`, `channels`, `title`, `alt`, `slides`, `format`, `link` and `first_comment`. Other `post.json` fields
(`approved_by`, `buffer`, ...) do not count, so the brain may record results there. If the hash changed since the request,
approve refuses and a new request is needed. A field that is absent adds nothing to the hash, so requests made before
`format`, `link` and `first_comment` were hashed still match when the post has none of them; one that has any of them
fails the check (closed) and needs a new request.

Thread items (`thread`) and email batches (`emails`) are hashed too, and shown on the card: the thread numbered 1/n after the
text, the emails numbered with to, cc, bcc, subject, draft id and plain body.

Publish gate: the brain publishes and sends itself, with the claude.ai Buffer and Gmail connector tools, and a Claude Code
hook in its settings stops any call that is not an approved request. `scripts/publish-gate.sh pre` as a PreToolUse hook and
`scripts/publish-gate.sh post` as a PostToolUse hook, both with the matcher
`mcp__claude_ai_Buffer__create_post|mcp__claude_ai_Buffer__edit_post|mcp__claude_ai_Gmail__send_message|mcp__claude_ai_Gmail__reply|mcp__claude_ai_Gmail__forward|mcp__claude_ai_Gmail__update_draft`,
POST the hook input to `/gate/pre` or `/gate/post` on the run's tool server with the run's own token
(`CHAT_AGENT_MCP_URL`/`CHAT_AGENT_MCP_TOKEN`, already in the brain's environment), so the check runs in the chat-agent against
`approvals.json` and only for the run's conversation. Pre answers `allow` or `deny <reason>`; the script exits 2 with the
reason on stderr, which the brain sees, and fails closed (no chat-agent run, a closed lease, an unreachable or older
chat-agent). Rules, against the approved requests of the conversation whose folder still hashes to the approved hash:

- `create_post`: `channelId` is the configured `publishChannels` id of one of the post's channels (an opaque id in
  `channels` only when it is one of those ids), not yet published there; `text` is exactly the approved `text`; a post with
  `thread` must carry every item in `metadata.<platform>.thread` (text first, then each item, exactly), one without may not
  thread; no repost/quote; a first comment equals `first_comment`, a link attachment's url equals `link`; every asset url and
  thumbnail is pinned to a commit (`raw.githubusercontent.com/<o>/<r>/<sha>/…` or `cdn.jsdelivr.net/gh/<o>/<r>@<sha>/…`) and
  its downloaded bytes have the sha256 of one of the approved files; image alt text equals `alt`, document title `title`; an
  `image` or `document` format needs assets.
- `edit_post`: only a post id the gate recorded from an approved `create_post`, and only with the approved content (fields
  left out are kept by Buffer and pass).
- Gmail: an email batch is a post folder whose `post.json` has `emails` (each `{to, cc, bcc, subject, body, html, draft_id,
  reply_to, reply_all, forward, thread_id, note}`, `note` shown to the operator: who and why) and channel `email`. The operator approves all of it (Approve, yes, send all) or
  some, by replying `send 1, 3` / `hold 2` to the card or typing `approve <id> 1,3` (recorded as `items`). `send_message` with
  a `draftId` must be an approved item's `draft_id`; without one, to/cc/bcc (any order and case), subject, body and html must
  equal an approved item; `reply` and `forward` must target its `reply_to` / `forward` message with its body; attachments only
  inside a draft. `update_draft` of a draft in a pending or approved request is refused, so an approved draft cannot change
  (the gate cannot read Gmail: that the draft holds what the card shows rests on the brain's `draft_id`).

Post reports the call that went out: its result id is recorded in the approval's `done` (`buffer:<channel>=<post id>`,
`email:<n>=<message id>`) and the approval becomes `published` once every channel or approved email is out, so the same
approval goes out once per channel or email. Two identical calls in flight at once can both pass; a restart between pre and
post forgets that one call. Every verdict is logged with the reason.

### Mini-PC setup for operator jobs (see also Operator machine checklist)

- Create a dedicated OS user (no sudo, no personal files, nothing else logged in) and run `chat-agent watch`
  as that user, e.g. as its launchd/systemd service. A job runs with that user's full environment.
- Sign the CLI the job uses into that user once (`gh auth login`, `claude` login, git identity/signing key)
  so a job can push branches and open PRs with a scoped token; prefer a fine-grained token limited to the
  repos the agent may touch.
- Clone the repos into a working directory owned by that user and set `operatorCwd=` to it (`~` expands).
- Keep `operators=` to identities you would give shell access to, and keep `operatorTimeout` tight.

Residual risks: web pages or tool output fetched by the operator brain can still inject into it; a locked
brain can still be talked into a bad reply text (replies are visible to the conversation); the operator
tier trusts the operators' identities and their servers; a compromised operator account owns the machine
running operatorBrain, so use a dedicated one.
