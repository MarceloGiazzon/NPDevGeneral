# Validate a model without Java

The model validator as a JavaScript package and a Python package. Both give the same report as the Java validator: the same findings,
texts, paths and order. They read models split into several files, packs, `npdev.lock` and downloaded packs, like Java does.

The packages are not published. Build them here, or take `npdev-validator-packages` from the latest
[Validator parity](https://github.com/marcelogiazzon/NPDevGeneral/actions/workflows/validator-parity.yml) run on GitHub.

## Build

Needs Java 17. From the repository root:

```
NPDevContract/dsl/gradlew -p NPDevContract/portable-validator packageValidator
```

The packages land in `<build root>/gradle/npdev-portable-validator/root/packages/npm` and `.../packages/python`.

## Use it from Node (22.3 or later)

```js
const { validateFile, validateModel, validateFiles } = require('npdev-validator');

const report = validateFile('model.json');          // from disk, with its fragments and packs
report.status;                                      // 'passed', 'warning' or 'failed'
report.diagnostics;                                 // [{ severity, code, message, path, suggestedFix, ... }]

validateModel({ namespace: 'shop', ... });          // one model in memory
validateFiles({ 'model.json': text, 'packs/x/pack.json': text });
```

TypeScript types are included. On the command line: `npdev-validate model.json` (exit 0 valid, 2 invalid, 64 wrong use).

## Use it in a browser

Load `npdev-validator.js` with a `<script>` tag and call `NPDevValidator.validateModel(...)` or `NPDevValidator.validateFiles(...)`.
Files that are fetched one by one go through `NPDevValidator.session(...)`: call `next()`, answer the path it needs with `give()`,
until it returns the report.

## Use it from Python (3.10 or later)

```
pip install <the packages/python folder>
```

```python
from npdev_validator import validate_file, validate_model, validate_files

report = validate_file("model.json")
```

For a model that is only in memory there are also `model_graph`, `files_graph`, `compose_files` and `lock_files`.

It installs `mini-racer`, a small JavaScript engine; Node is not needed. The command `npdev-validate model.json` works here too.

## Put it online with Cloudflare

`cloudflare/` is the validation service (`NPDevMcp/README.md`) without a computer behind it. It fits the free plan:

- **The page** is a static file. The validator runs in the visitor's browser, so the model is never sent.
- **`/mcp`** is for a chat AI's custom connector, with every tool of `NPDevMcp/server.py` that needs no computer: the guides and keywords
  (`npdev_docs`), the authoring rules, schemas, examples, fixes, known limits, the public pack catalog, validation, and questions about one
  model (`npdev_inspect_*`, `npdev_graph_*`, `npdev_app_context`, `npdev_author_tier`), and what a change to a model does
  (`npdev_migration_diff`, `npdev_author_diff_gate`, `npdev_impact`). A model is passed as `model`, not as a path, and
  the files it points to (fragments, modules, packs, and `npdev.lock`) in `files`: `{"fragments/orders.json": <content>}`. `POST /api/validate` takes a
  model, or `{"model": ..., "files": {...}}`. These validate on Cloudflare, in one Durable Object that stays in memory. Nothing is stored
  or logged, there is no token, and each address gets 30 validations and 240 other calls a minute.

```
python scripts/quality/run-validator-parity.py                     # builds what build.py needs, and checks it
python NPDevContract/portable-validator/cloudflare/build.py
npx wrangler deploy --cwd <build root>/gradle/npdev-portable-validator/cloudflare
python NPDevContract/portable-validator/cloudflare/check.py --url <the address it printed>
```

`build.py` collects what the tools serve from this repository, and the pack catalog from the public pack repository: run it and deploy
again to bring the copy up to date. `knowledge.js` answers from that, and `check.py` compares its answers with the Python ones.

A file that did not arrive is named in `nextStep`, all of them at once. `npdev.lock` holds the digest of each pack's exact bytes, which a chat AI
never sends back unchanged: a lock that does not fit is worked out again from the packs that arrived, and `nextStep` says so. A pack that
`from` names in a public GitHub repository (`git+https://github.com/<owner>/<repo>//<folder>@<tag>`) is read from GitHub, with the
files it points to and the packs that it names by `from` itself (`github.js`): at most 45 requests per call. GitHub sees the address of
the pack, nothing about the model. Private repositories, other hosts and `oci://` are not read: put those packs in `files` and point to
them by `$ref`, or validate on a computer. Together the files may have 2 MB. A pack.json alone is checked too, inside a small
application made for it (`pack.js`); the packs it needs go in `files`, as `packs/<id>/pack.json`, and its own `$ref` files are not supported. Not in it: anything that generates, builds or runs an app, or writes files. The first validation of a fresh copy
costs about half a second of processor time, far above the 10 ms the free plan gives a plain Worker; measured there on 2026-12-31, a
Durable Object is allowed it. Error 1102 would mean that this changed; the page keeps working even then.

### What a change does

The three tools about a change are the Java that the command line runs (the migration classifier and the authoring diff gate of
the generator, the reference index and the pack diff of the dsl), converted by `NPDevContract/portable-change`. The Worker gets
one file with the validator and these tools, so the converted Java is there only once. The page gets the validator alone. In the
call, the two sides are `baseline` and `current` (`previous` and `submitted` for the diff gate), each with `baselineFiles` and so on
when it is split. `npdev impact` is put together in JavaScript (`NPDevContract/portable-change/js/host.js`); without a generated app, it names no
files of one. For a model that cannot be put together, `npdev impact` refuses in the words of the command line's own composer
and the online tool in the words of the Java; both refuse. `npdev_author_submit` is not online: it writes files.

```
bash NPDevContract/dsl/gradlew -p NPDevContract/portable-change packageChange -Pcombined
python NPDevContract/portable-change/parity/run.py --combined     # the same answers as the Java, or it fails
```

`run.py` changes the sample models and the test models that `run-validator-parity.py` recorded, so run that one first.

## What is different from Java

- A pack that is not on disk is not downloaded; the finding says which one is missing. Fetch it with `npdev pack add` first.
- `\N{...}` in a regular expression is accepted without checking that the character name exists.
- The release gate options (`--releaseGate`) exist only in the Java command.

## How it stays equal

There is one set of rules: the Java in `NPDevContract/dsl`. The build converts it to JavaScript with TeaVM, and the Python package runs
that same file. This folder holds only what cannot be converted: a JSON tree, a JSON Schema checker, a check of regular
expressions, SHA-256 and access to files.

`python scripts/quality/run-validator-parity.py` runs all three on every model the dsl's own tests validate, on the sample models, on
damaged copies of both and on regular expressions, and fails on one different character. GitHub runs it on every push that touches
the validator. A new rule with a Java test is therefore compared by itself.

If it fails:

- **"does not support the JSON Schema keyword"**: a schema uses a keyword for the first time. Add it to `PortableSchema`.
- **The conversion stops on a missing class or method**: the dsl uses something of Java the converter does not have. Use a simpler
  call in the dsl, or supply it under `src/main/java`.
- **A text differs**: the dsl prints a message that comes from Java or from a library, or prints a `Set.of(...)`, whose order changes
  on every run. Write the text in the dsl, and keep printed names in a `List`.
