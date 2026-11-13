<p align="center"><img src=".github/banner.svg" alt="agents-kmp" width="100%"></p>

Headless Homebase agents built on the chat-kmp libraries, running on the JVM.

## What's here

| Folder | What it is |
|---|---|
| [`chat-agent/`](chat-agent/README.md) | A Homebase Chat agent: watches conversations, summons a brain (`claude -p`) when addressed, and gives it chat tools over MCP. |
| `chat-kmp/` | Git submodule. Gradle builds `homebase-api`, `homebase-chat` and their project dependencies from its source, with its version catalog. Nothing is published to Maven. |

The chat-agent has two tiers. Operators get a privileged brain with the full environment. Everyone else gets a locked brain, which has chat tools only when `lockedTools=chat` is set. It can also send typed messages (polls, events, groodles, contacts, locations, view-once media), interactive agent UI cards, schedules, an approval gate for publishing, voice notes and replies, and calls. See [`chat-agent/README.md`](chat-agent/README.md) for configuration, security, and the full tool list.

## Quick start

```bash
git clone --recurse-submodules git@github.com:homebase-id/agents-kmp.git
# already cloned without it:
git submodule update --init

./gradlew :chat-agent:test
./gradlew :chat-agent:distTar   # chat-agent/build/distributions/chat-agent.tar.gz
```

## How it fits together

```mermaid
flowchart LR
  chat([Homebase chat]) -->|new message| watcher[chat-agent watch]
  watcher -->|summons| brain["brain (claude -p)"]
  brain <-->|per-run MCP| tools[chat tools]
  tools -->|send, react, cards| chat
  sub[[chat-kmp submodule<br/>homebase-api, homebase-chat]] -.-> watcher
```

The watcher holds the credentials and makes every call. Each brain run gets its own loopback MCP endpoint and token, scoped to the conversation that triggered it.

## Deploy

Build the tarball with `./gradlew :chat-agent:distTar` (`chat-agent/build/distributions/chat-agent.tar.gz`, only a JDK 21 is needed on the box) and run it as a systemd service or a rootless podman quadlet: see `chat-agent/deploy/` and the Deploy section of [`chat-agent/README.md`](chat-agent/README.md). Keep a tagged copy of the previous image or tarball as the rollback point.

## Bumping chat-kmp

```bash
git -C chat-kmp fetch && git -C chat-kmp checkout <sha> && git add chat-kmp
git commit -m "chat-kmp <sha>"
```

## Notes

On a 16 GB Mac, run one Gradle invocation at a time (`~/.chatkmp-locks/gradle-locked.sh <tasks>`).
