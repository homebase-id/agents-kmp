#!/bin/sh
# Claude Code hook for the operator brain: `publish-gate.sh pre` (PreToolUse) and `publish-gate.sh post` (PostToolUse) on
# Buffer create_post/edit_post and Gmail send_message/reply/forward/update_draft. The chat-agent checks each call against
# its approvals (the post folder's approved text, thread, files and channels; an email batch's approved numbers) and
# answers "allow" or "deny <reason>"; post reports what went out so the same approval cannot go out twice.
# It reaches the chat-agent with the run's own tool-server token (CHAT_AGENT_MCP_URL/TOKEN from the brain's environment).
# Fails closed: no chat-agent run, an unreachable gate or any other answer = denied (exit 2, the reason on stderr).
event=${1:-pre}
deny() { [ "$event" = pre ] || exit 0; printf 'publish gate: %s\n' "$*" >&2; exit 2; }
[ -n "${CHAT_AGENT_MCP_URL:-}" ] && [ -n "${CHAT_AGENT_MCP_TOKEN:-}" ] \
  || deny "this run is not a chat-agent run, so nothing can be checked against an approval; publishing and sending only work inside one"
out=$(curl -fsS --max-time 100 -H "Authorization: Bearer $CHAT_AGENT_MCP_TOKEN" -H 'content-type: application/json' \
  --data-binary @- "${CHAT_AGENT_MCP_URL%/mcp}/gate/$event" 2>&1) || deny "the chat-agent did not answer ($out; a 404 means a chat-agent without the gate: redeploy); nothing was sent"
[ "$event" = pre ] || exit 0
[ "$out" = allow ] && exit 0
case "$out" in "deny "*) deny "${out#deny }" ;; *) deny "unexpected answer: $out" ;; esac
