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

It installs `mini-racer`, a small JavaScript engine; Node is not needed. The command `npdev-validate model.json` works here too.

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
