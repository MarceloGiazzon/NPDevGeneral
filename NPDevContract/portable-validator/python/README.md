# npdev-validator

Validates [NPDev](https://github.com/MarceloGiazzon/NPDevGeneral) application models (`model.json`) from Python, without Java.
NPDev is a model-driven platform: you describe an application in JSON and it generates a Spring Boot application from it.

The package runs NPDev's own Java validator converted to JavaScript, so it gives the same report: the same findings, texts,
paths and order. It reads models split into several files, packs, `npdev.lock` and downloaded packs. It sends nothing anywhere.
It installs `mini-racer`, a small JavaScript engine; Node is not needed.

NPDev is before 1.0: the model language and these functions may change between versions.

## Install

```
pip install npdev-validator
```

Needs Python 3.10 or later.

## Command line

```
npdev-validate model.json
```

It prints the report as JSON. Exit code 0: valid (warnings allowed), 2: invalid, 64: wrong use. `python -m npdev_validator`
does the same.

## From Python

```python
from npdev_validator import validate_file, validate_model, validate_files

report = validate_file("model.json")                # from disk, with its fragments and packs
report["status"]                                    # "passed", "warning" or "failed"
report["diagnostics"]                               # [{"severity", "code", "message", "path", "suggestedFix", ...}]

validate_model({"namespace": "shop", ...})          # one model in memory, as a dict or as JSON text
validate_files({"model.json": text, "packs/x/pack.json": text})      # several files in memory
```

Also: `model_graph` / `files_graph` (what points at what), `compose_files` (the model with its fragments, modules and packs put
in) and `lock_files` (the `npdev.lock` of the packs that are among the files).

## What is different from the Java validator

- A pack that is not on disk is not downloaded; the finding says which one is missing.
- `\N{...}` in a regular expression is accepted without checking that the character name exists.
- The release gate options exist only in the Java command.

## Licence

Apache-2.0 for NPDev's code. The generated file also carries parts of the TeaVM class library (Apache-2.0), ThreeTen Backport
(BSD-3-Clause) and Unicode CLDR data (Unicode licence): see `THIRD-PARTY-NOTICES.txt`.
