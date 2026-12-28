---
description: Build and run a working application with NPDev from a plain-language request ("build me an app for a vet clinic", inventory, bookings, approvals, any records with screens, roles or workflows), or change an NPDev model.json. You write one JSON model; NPDev generates screens, REST API, database and login.
argument-hint: "[what the app is for]"
---

Deliver a validated `model.json` and a running app. Never hand-write the app's Java, SQL or UI, and do not read NPDev's docs or source: the two sources below are enough.

`NP` below means this command (use `python3` if there is no `python`; do not `cd` into the NPDev clone):

```sh
python "${CLAUDE_PLUGIN_ROOT}/scripts/npdev_plugin.py" npdev --root '${user_config.npdev_root}'
```

1. **The request.** Ask only if you cannot tell what the records are or who may do what; otherwise choose sensibly and say what you assumed.
2. **The format.** Save the request, in the user's words, to a text file with your file tool (never put it in a shell command: the shell would run or expand what was pasted), then load the authoring context and follow it:
   `NP ai context --detail auto --ask-file <that file>`
   (use `--detail standard` if the result is too thin for roles, states, reports or integrations).
3. **The folder.** `NP init <folder>` (outside the NPDev clone; it writes model.json, config.json, db.definition.json). For an app close to a sample: `NP init --list`, then `--from <sample>`.
4. **The model.** Replace `<folder>/model.json` with the user's app; keep the `namespace` and `dslVersion` that `init` wrote.
5. **Validate until it passes.** A structure check runs by itself when you save. Then run `NP validate model <folder>/model.json --human`, or the MCP tool `npdev_validate` with an **absolute** path. Stuck on an error: MCP `npdev_search_fix` or `npdev_search_examples`.
6. **Test the rules** when the app has a flow with a rule or a role in it: one allowed and one refused case each, as files in `<folder>/acceptance`. MCP `npdev_search_examples` "model tests" shows the format; run them with `npdev_test_model`. No app is needed.
7. **Run it** with the `npdev:run-app` skill. First time on a machine, `NP doctor` says what is missing and `NP setup` builds NPDev's own jars once.

Finish with: the address to open, where the login key or first administrator file is, what the app does, and what you assumed.
