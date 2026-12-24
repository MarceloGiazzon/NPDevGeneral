// Phone helpers shared by both generated UIs: which keyboard and autofill a text field wants, and shrinking a large photo
// in the browser before it is uploaded. One source: the experience client imports it, the Business UI loads it as a plain
// script (views/mobile.js), so there is no import/export here and no text of its own (callers label their buttons).
(function (root) {
  "use strict";
  var MAX_SIDE = 2048;
  var KINDS = { email: "email", tel: "tel", url: "url" };
  var PHONE_WORDS = /^(phone|telephone|tel|mobile|cellphone|whatsapp|telefone|celular)$/;
  var SHRINKABLE = /^image\/(jpeg|png|webp|heic|heif|bmp)$/;
  var EXTENSIONS = { "image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp" };

  // "email" | "tel" | "url" | null. A declared widget wins; otherwise a plain string field's name says it.
  function kindOf(name, widget, type) {
    if (KINDS[widget]) return widget;
    if ((widget && widget !== "text") || (type && type !== "string")) return null;
    var words = String(name || "").replace(/([a-z0-9])([A-Z])/g, "$1 $2").toLowerCase().split(/[^a-z0-9]+/).filter(Boolean);
    var last = words[words.length - 1] || "", before = words[words.length - 2] || "";
    if (/^e?mail$/.test(last) && (last === "email" || before === "e")) return "email";
    if (last === "address" && before === "email") return "email";
    if (PHONE_WORDS.test(last) || (last === "number" && PHONE_WORDS.test(before))) return "tel";
    return /^(url|website|homepage)$/.test(last) ? "url" : null;
  }

  // Sets the keyboard and autofill hints. The input type changes only for a declared widget: a guess from a name must
  // not add the browser's format check to a field the model left as free text.
  function applyKeyboard(input, name, widget, type) {
    var kind = input ? kindOf(name, widget, type) : null;
    if (!kind) return null;
    if (widget === kind) input.setAttribute("type", kind);
    input.setAttribute("inputmode", kind);
    input.setAttribute("autocomplete", kind);
    input.setAttribute("autocapitalize", "none");
    input.setAttribute("spellcheck", "false");
    return kind;
  }

  function isImageOnly(types) {
    return Array.isArray(types) && types.length > 0 && types.every(function (t) { return String(t).toLowerCase().indexOf("image/") === 0; });
  }

  // A field that should offer the camera: only images are accepted, or nothing is declared and the name says photo.
  function isPhotoField(name, types) {
    return types && types.length ? isImageOnly(types) : /photo|picture|foto/i.test(String(name || ""));
  }

  function isTouch() {
    try { return Boolean(root.matchMedia && root.matchMedia("(pointer: coarse)").matches); } catch (e) { return false; }
  }

  // The size that fits maxSide on the longer edge; never larger than the original.
  function fitSize(width, height, maxSide) {
    var scale = Math.min(1, maxSide / Math.max(width, height, 1));
    return { width: Math.max(1, Math.round(width * scale)), height: Math.max(1, Math.round(height * scale)), scaled: scale < 1 };
  }

  // The format to write, among the ones the field accepts; a png stays a png.
  function outputType(type, allowed) {
    var order = type === "image/png" ? ["image/png", "image/jpeg", "image/webp"] : ["image/jpeg", "image/png", "image/webp"];
    return order.filter(function (t) { return !allowed.length || allowed.indexOf(t) >= 0; })[0] || null;
  }

  // Resolves to a smaller File, or to the file itself: not a still image, already small enough, or anything failed.
  // options = {maxBytes, contentTypes, maxSide}; env (tests) = the window that decodes and draws.
  async function shrinkImage(file, options, env) {
    var o = options || {}, win = env || root;
    try {
      var type = String((file && file.type) || "").toLowerCase();
      if (!SHRINKABLE.test(type)) return file;
      var allowed = (o.contentTypes || []).map(function (t) { return String(t).toLowerCase(); });
      var typeOk = !allowed.length || allowed.indexOf(type) >= 0;
      // "from-image" turns the picture the way the camera held it; a browser that cannot keeps the original file
      var picture = await win.createImageBitmap(file, { imageOrientation: "from-image" });
      var size = fitSize(picture.width, picture.height, o.maxSide || MAX_SIDE);
      var out = outputType(type, allowed);
      if (!out || (!size.scaled && typeOk && !(o.maxBytes > 0 && file.size > o.maxBytes))) return file;
      var canvas = win.document.createElement("canvas");
      var width = size.width, height = size.height, quality = 0.85, blob = null;
      for (var attempt = 0; attempt < 6; attempt++) {
        canvas.width = width;
        canvas.height = height;
        var pen = canvas.getContext("2d");
        if (out === "image/jpeg") { pen.fillStyle = "#ffffff"; pen.fillRect(0, 0, width, height); }
        pen.drawImage(picture, 0, 0, width, height);
        blob = await new Promise(function (resolve) { canvas.toBlob(resolve, out, quality); });
        if (!blob || !(o.maxBytes > 0) || blob.size <= o.maxBytes) break;
        if (quality > 0.6 && out !== "image/png") { quality -= 0.15; continue; }
        width = Math.max(1, Math.round(width * 0.75));
        height = Math.max(1, Math.round(height * 0.75));
        if (out === "image/png" && (!allowed.length || allowed.indexOf("image/jpeg") >= 0)) out = "image/jpeg";
      }
      if (picture.close) picture.close();
      if (!blob || (blob.type && blob.type !== out) || (typeOk && blob.size >= file.size)) return file;
      var name = String(file.name || "photo").replace(/\.[^./\\]*$/, "") + EXTENSIONS[out];
      return new win.File([blob], name, { type: out, lastModified: file.lastModified });
    } catch (e) {
      return file;
    }
  }

  root.npdevMobile = { kindOf: kindOf, applyKeyboard: applyKeyboard, isImageOnly: isImageOnly, isPhotoField: isPhotoField,
    isTouch: isTouch, fitSize: fitSize, shrinkImage: shrinkImage };
})(typeof window !== "undefined" ? window : globalThis);
