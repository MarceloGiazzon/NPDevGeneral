---
description: Build, start or restart an NPDev app from the folder that holds its model.json.
argument-hint: "[app folder]"
---

App folder: `$ARGUMENTS` (if empty, the folder with the NPDev `model.json` you are working on; ask if unclear).

`NP` means (use `python3` if there is no `python`):

```sh
python "${CLAUDE_PLUGIN_ROOT}/scripts/npdev_plugin.py" npdev --root '${user_config.npdev_root}'
```

1. `NP run app --model <folder>/model.json` — run it in the background (a first build takes several minutes). It generates `<folder>-app`, builds, starts, waits until healthy and leaves it running. The result is JSON: `ok`, `openUrl`, `diagnostics`, and `apiKeyFile` or, for an app with accounts, `signInFile`.
2. On failure act on `diagnostics`: port in use, add `--port 8081`; missing jars, `NP setup` once; missing Java, `NP doctor`.
3. Tell the user the `openUrl` and where to sign in: the login key is in the `apiKeyFile`, or the first administrator's username and password are in the `signInFile`. Do not print either.

To stop it: `<folder>-app/_ops/Stop-App.ps1` (Windows) or `<folder>-app/_ops/stop-app.sh`.
To keep editing with changes applied to the running app, use `NP dev --model <folder>/model.json` in the background instead of `run app`.
