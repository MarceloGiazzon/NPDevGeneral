export type Severity = 'error' | 'warning' | 'info';

export interface Diagnostic {
  layer: string;
  severity: Severity;
  code?: string;
  message: string;
  path?: string;
  concept?: string;
  field?: string;
  section?: string;
  ruleName?: string;
  suggestedFix?: string;
  helpKey?: string;
  boundaryId?: string;
}

export interface Report {
  contractVersion: string;
  status: 'passed' | 'warning' | 'failed';
  model: string;
  summary: { errors: number; warnings: number };
  diagnostics: Diagnostic[];
}

/** What stands at a path: a file, a folder, or null for nothing. `real` is the path after links are followed. */
export type Entry = { text: string; real?: string } | { base64: string; real?: string } | { children: string[]; real?: string } | null;

export interface DiskOptions {
  /** Folder of downloaded packs. Default: NPDEV_PACK_CACHE_ROOT, else <home>/.npdev/packs. */
  packCache?: string;
  /** Folders searched for a locked pack that is not in the cache. Default: NPDEV_PACK_MIRRORS. */
  packMirrors?: string[];
}

export interface Session {
  next(): { needs: string; report?: undefined } | { report: Report; needs?: undefined };
  give(path: string, entry: Entry): void;
}

/** Validates one model given as JSON text or as an object. */
export function validateModel(model: string | object): Report;
/** Validates files that are only in memory, by relative path. `model` names the main file (default model.json). */
export function validateFiles(files: Record<string, string | object>, model?: string): Report;
/** Node only: validates a model on disk, with its fragments and packs. */
export function validateFile(path: string, options?: DiskOptions & { read?: (path: string) => Entry }): Report;
/** For a host that reads files in its own way (it may do so asynchronously between next() and give()). One at a time. */
export function session(modelPath: string, options?: DiskOptions): Session;

declare const validator: {
  validateModel: typeof validateModel;
  validateFiles: typeof validateFiles;
  validateFile: typeof validateFile;
  session: typeof session;
};
export default validator;
