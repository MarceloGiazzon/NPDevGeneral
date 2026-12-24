#!/usr/bin/env bash
# PostToolUse hook of the NPDev plugin. It runs after every file edit, so Python starts only when the
# edited file can be a model.json; npdev_plugin.py decides the rest.
event=$(cat)
case "$event" in
  *[Mm]odel.json*) ;;
  *) exit 0 ;;
esac
# The first candidate that can run: on Windows `python3` is often the Microsoft Store stub, which cannot.
for py in "$CLAUDE_PLUGIN_OPTION_PYTHON" python3 python py; do
  if [ -n "$py" ] && "$py" -c '' >/dev/null 2>&1; then
    printf '%s' "$event" | "$py" "$(dirname -- "$0")/npdev_plugin.py" hook
    exit $?
  fi
done
exit 0
