# npdev-validator

Validates [NPDev](https://github.com/MarceloGiazzon/NPDevGeneral) application models (`model.json`) without Java. NPDev is a
model-driven platform: you describe an application in JSON and it generates a Spring Boot application from it.

The package is NPDev's own Java validator converted to JavaScript, so it gives the same report: the same findings, texts, paths
and order. It reads models split into several files, packs, `npdev.lock` and downloaded packs. It has no dependencies and sends
nothing anywhere.

NPDev is before 1.0: the model language and these functions may change between versions.

## Install

```
npm install npdev-validator
```

Needs Node 22.3 or later. TypeScript types are included.

## Command line

```
npx npdev-validator model.json
```

Once installed, the command is `npdev-validate model.json`. It prints the report as JSON. Exit code 0: valid (warnings
allowed), 2: invalid, 64: wrong use.

## From JavaScript or TypeScript

```js
import { validateFile, validateModel, validateFiles } from 'npdev-validator';
// or: const { validateFile } = require('npdev-validator');

const report = validateFile('model.json');          // from disk, with its fragments and packs
report.status;                                      // 'passed', 'warning' or 'failed'
report.diagnostics;                                 // [{ severity, code, message, path, suggestedFix, ... }]

validateModel({ namespace: 'shop', ... });          // one model in memory, as an object or as JSON text
validateFiles({ 'model.json': text, 'packs/x/pack.json': text });     // several files in memory
```

Also: `modelGraph` / `filesGraph` (what points at what), `composeFiles` (the model with its fragments, modules and packs put in)
and `lockFiles` (the `npdev.lock` of the packs that are among the files).

## In a browser

Load `npdev-validator.js` with a `<script>` tag and call `NPDevValidator.validateModel(...)` or
`NPDevValidator.validateFiles(...)`. `validateFile` needs Node.

## What is different from the Java validator

- A pack that is not on disk is not downloaded; the finding says which one is missing.
- `\N{...}` in a regular expression is accepted without checking that the character name exists.
- The release gate options exist only in the Java command.

## Licence

Apache-2.0 for NPDev's code. The generated file also carries parts of the TeaVM class library (Apache-2.0), ThreeTen Backport
(BSD-3-Clause) and Unicode CLDR data (Unicode licence): see `THIRD-PARTY-NOTICES.txt`.
