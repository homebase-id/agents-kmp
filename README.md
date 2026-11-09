# agents-kmp

Headless Homebase agents built on the chat-kmp libraries. Each agent lives in its own folder; so
far that is [`chat-agent/`](chat-agent/README.md).

chat-kmp is a git submodule at `chat-kmp/`. Gradle builds `homebase-api`, `homebase-chat` and
their project dependencies straight from its source, with its version catalog. Nothing is
published to Maven.

## Clone

```bash
git clone --recurse-submodules git@github.com:homebase-id/agents-kmp.git
# already cloned without it:
git submodule update --init
```

## Bump chat-kmp

```bash
git -C chat-kmp fetch && git -C chat-kmp checkout <sha> && git add chat-kmp
git commit -m "chat-kmp <sha>"
```

## Build, test, package

```bash
./gradlew :chat-agent:test
./gradlew :chat-agent:distTar   # chat-agent/build/distributions/chat-agent.tar.gz
```

On the 16 GB Mac run one Gradle invocation at a time (`~/.chatkmp-locks/gradle-locked.sh <tasks>`).

## Deploy to Yantra (marketing agent)

```bash
git rev-parse --short HEAD   # <sha> for the rollback tag below
./gradlew :chat-agent:distTar
scp chat-agent/build/distributions/chat-agent.tar.gz marketing@yantra-box.tailc8a53d.ts.net:~/chat-agent.tar.gz
ssh marketing@yantra-box.tailc8a53d.ts.net
```

On the box, as `marketing`:

```bash
podman tag localhost/marketing-agent:latest localhost/marketing-agent:pre-<sha>   # rollback point
cd ~/setup && rm -rf chat-agent && tar xzf ~/chat-agent.tar.gz
cp chat-agent/deploy/marketing/* .   # agent.conf is only installed when ~/data has none
bash install-user.sh                 # podman build, quadlet install, daemon-reload
systemctl --user restart marketing-agent
journalctl --user -u marketing-agent -f
```

Roll back with `podman tag localhost/marketing-agent:pre-<sha> localhost/marketing-agent:latest`
and a restart. First-time box setup (user, subuids, egress rules) is
`sudo bash setup-root.sh` from the same folder.
