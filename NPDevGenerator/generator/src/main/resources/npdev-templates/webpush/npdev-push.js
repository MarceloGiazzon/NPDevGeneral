/*
 * NPDev web push: "notify me on this device", for the shell's bell panel and the /x/ screens. Loaded only by apps with
 * notify.webPush.enabled. The browser asks for permission only when the person presses the button.
 */
(function (win, doc) {
  "use strict";
  if (win.NPDevPush) return;

  var WORKER_URL = "/npdev-push-sw.js";
  var WORKER_SCOPE = "/npdev-push/"; // no page lives there: this worker never controls one
  var OWNER_KEY = "npdev.push.owner";
  var TOKEN_KEYS = ["npdev.shell.token", "npdev.businessUi.apiKey"];
  var configPromise = null;

  function read(key) {
    try { return win.localStorage.getItem(key) || ""; } catch (ignored) { return ""; }
  }

  function write(key, value) {
    try {
      if (value) win.localStorage.setItem(key, value);
      else win.localStorage.removeItem(key);
    } catch (ignored) { /* private mode: nothing is remembered */ }
  }

  // The same headers the shell and the /x/ client send.
  function headers(hasBody) {
    var out = { "X-NPDev-Request": "1" };
    var token = read(TOKEN_KEYS[0]) || read(TOKEN_KEYS[1]);
    var locale = read("npdev.ui.locale");
    if (locale) out["X-Tag-locale"] = locale;
    if (token) {
      out["Authorization"] = "Bearer " + token;
      out["X-Api-Key"] = token;
    }
    if (hasBody) out["Content-Type"] = "application/json";
    return out;
  }

  function api(method, path, body) {
    var init = { method: method, headers: headers(body !== undefined), credentials: "same-origin" };
    if (body !== undefined) init.body = JSON.stringify(body);
    return win.fetch(path, init).then(function (res) {
      if (!res.ok) throw new Error("HTTP " + res.status);
      return res.status === 204 ? null : res.json();
    });
  }

  function config() {
    if (!configPromise) {
      configPromise = api("GET", "/api/push/config").catch(function () {
        configPromise = null; // not signed in yet, or offline: ask again next time
        return { enabled: false };
      });
    }
    return configPromise;
  }

  function supported() {
    return !!(win.navigator.serviceWorker && win.PushManager && win.Notification);
  }

  function appleMobile() {
    var nav = win.navigator;
    return /iPad|iPhone|iPod/.test(nav.userAgent) || (nav.platform === "MacIntel" && nav.maxTouchPoints > 1);
  }

  // Why this browser cannot subscribe, as a sentence for the person; "" when it can.
  function obstacle() {
    if (!win.isSecureContext) {
      return NPDevI18n.t("shell.push.needsHttps", "Device notifications need a secure (https) address.");
    }
    if (!supported()) {
      return appleMobile()
        ? NPDevI18n.t("shell.push.iosHome", "On iPhone or iPad, add this app to the Home Screen and open it from there.")
        : NPDevI18n.t("shell.push.unsupported", "This browser cannot receive notifications.");
    }
    if (win.Notification.permission === "denied") {
      return NPDevI18n.t("shell.push.blocked",
        "Notifications are blocked. Allow them in the browser's site settings.");
    }
    return "";
  }

  function registration(create) {
    return win.navigator.serviceWorker.getRegistration(WORKER_SCOPE).then(function (found) {
      // getRegistration also answers with a wider worker (the offline shell's, at "/"): only ours counts.
      var mine = found && found.scope.slice(-WORKER_SCOPE.length) === WORKER_SCOPE ? found : null;
      if (mine || !create) return mine;
      return win.navigator.serviceWorker.register(WORKER_URL, { scope: WORKER_SCOPE });
    });
  }

  function activated(reg) {
    if (reg.active) return Promise.resolve(reg);
    return new Promise(function (resolve, reject) {
      var worker = reg.installing || reg.waiting;
      if (!worker) { reject(new Error("no worker")); return; }
      worker.addEventListener("statechange", function () {
        if (worker.state === "activated") resolve(reg);
        else if (worker.state === "redundant") reject(new Error("the worker failed"));
      });
    });
  }

  function current() {
    return registration(false).then(function (reg) {
      return reg ? reg.pushManager.getSubscription() : null;
    });
  }

  function keyBytes(base64Url) {
    var text = base64Url.replace(/-/g, "+").replace(/_/g, "/");
    var raw = win.atob(text + "===".slice((text.length + 3) % 4));
    var out = new Uint8Array(raw.length);
    for (var i = 0; i < raw.length; i++) out[i] = raw.charCodeAt(i);
    return out;
  }

  function sameKey(subscription, publicKey) {
    var used = subscription.options && subscription.options.applicationServerKey;
    if (!used) return true;
    var a = new Uint8Array(used);
    var b = keyBytes(publicKey);
    if (a.length !== b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (a[i] !== b[i]) return false;
    }
    return true;
  }

  function subscribe(publicKey) {
    return registration(true).then(activated).then(function (reg) {
      return reg.pushManager.getSubscription().then(function (old) {
        // Made for another key pair (the server's keys changed): it can no longer be used.
        if (old && !sameKey(old, publicKey)) return old.unsubscribe().then(function () { return null; });
        return old;
      }).then(function (subscription) {
        return subscription || reg.pushManager.subscribe({
          userVisibleOnly: true,
          applicationServerKey: keyBytes(publicKey)
        });
      });
    });
  }

  function register(subscription) {
    var json = subscription.toJSON();
    return api("POST", "/api/push/subscriptions",
      { endpoint: json.endpoint, keys: json.keys, home: win.location.pathname });
  }

  function enable(cfg) {
    // Asked first, straight from the tap: Safari refuses the question otherwise.
    return Promise.resolve(win.Notification.requestPermission()).then(function (permission) {
      if (permission !== "granted") throw new Error(permission);
      return subscribe(cfg.publicKey);
    }).then(function (subscription) {
      return register(subscription).then(function () {
        write(OWNER_KEY, cfg.owner);
      }, function (error) {
        return subscription.unsubscribe().then(function () { throw error; });
      });
    });
  }

  function forget() {
    return current().then(function (subscription) {
      write(OWNER_KEY, "");
      if (!subscription) return null;
      return api("POST", "/api/push/subscriptions/remove", { endpoint: subscription.endpoint })
        .catch(function () { /* the server also drops it at the push service's first "gone" */ })
        .then(function () { return subscription.unsubscribe(); });
    });
  }

  // Sign-out calls this BEFORE the token is dropped. Never holds the sign-out for more than three seconds.
  function signOut() {
    if (!supported()) return Promise.resolve();
    var done = forget().catch(function () {});
    return Promise.race([done, new Promise(function (resolve) { win.setTimeout(resolve, 3000); })]);
  }

  // On each load: keep the server's row fresh, and hand a shared device over -- when somebody else is signed in now,
  // this browser's subscription is dropped (they can turn it on for themselves).
  function sync() {
    var owner = read(OWNER_KEY);
    if (!owner || !supported()) return Promise.resolve();
    return config().then(function (cfg) {
      if (!cfg.enabled) return null;
      if (cfg.owner !== owner) {
        return current().then(function (subscription) {
          write(OWNER_KEY, "");
          return subscription && subscription.unsubscribe();
        });
      }
      if (win.Notification.permission !== "granted") return null;
      return subscribe(cfg.publicKey).then(register);
    }).catch(function () { /* next load tries again */ });
  }

  function button(text, run) {
    var b = doc.createElement("button");
    b.type = "button";
    b.textContent = text;
    b.addEventListener("click", function () {
      b.disabled = true;
      run();
    });
    return b;
  }

  function draw(slot, cfg, notice) {
    var why = obstacle();
    var on = why ? Promise.resolve(false) : current().then(function (subscription) {
      return !!subscription && read(OWNER_KEY) === cfg.owner && win.Notification.permission === "granted";
    }).catch(function () { return false; });
    return on.then(function (isOn) {
      var box = doc.createElement("div");
      box.className = "np-push";
      var status = doc.createElement("p");
      status.className = "np-push-status";
      status.setAttribute("role", "status");
      status.textContent = notice || why ||
        (isOn ? NPDevI18n.t("shell.push.on", "This device receives notifications.") : "");
      box.appendChild(status);
      if (!why && !isOn) {
        box.appendChild(button(NPDevI18n.t("shell.push.enable", "Notify me on this device"), function () {
          enable(cfg).then(function () { draw(slot, cfg, ""); }, function () {
            draw(slot, cfg, obstacle() ||
              NPDevI18n.t("shell.push.failed", "Could not turn notifications on. Try again."));
          });
        }));
      }
      if (!why && isOn) {
        box.appendChild(button(NPDevI18n.t("shell.push.test", "Send a test"), function () {
          api("POST", "/api/push/test", { title: NPDevI18n.t("shell.push.testTitle", "Test notification") })
            .then(function () {
              draw(slot, cfg, NPDevI18n.t("shell.push.testSent", "Test sent. It should arrive in a moment."));
            }, function () {
              draw(slot, cfg, NPDevI18n.t("shell.push.testFailed", "Could not send the test. Try again."));
            });
        }));
        box.appendChild(button(NPDevI18n.t("shell.push.disable", "Stop notifications on this device"), function () {
          forget().catch(function () {}).then(function () { draw(slot, cfg, ""); });
        }));
      }
      slot.replaceChildren(box);
    });
  }

  // Puts the controls into `slot`; leaves it empty when web push is not available to this person.
  function mount(slot) {
    return config().then(function (cfg) {
      return cfg.enabled ? draw(slot, cfg, "") : null;
    });
  }

  // The /x/ screens have no bell: a "Notifications" button in their top bar opens the same controls.
  function mountExperience() {
    var app = doc.getElementById("app");
    if (!app || win.location.pathname.indexOf("/x/") !== 0) return;
    function attach() {
      var header = app.querySelector("header.topbar");
      if (!header) return false;
      config().then(function (cfg) {
        if (!cfg.enabled || header.querySelector(".np-push-toggle")) return;
        var panel = doc.createElement("div");
        panel.className = "np-push-panel";
        panel.hidden = true;
        var toggle = doc.createElement("button");
        toggle.type = "button";
        toggle.className = "np-push-toggle";
        toggle.textContent = NPDevI18n.t("shell.push.title", "Notifications");
        toggle.setAttribute("aria-expanded", "false");
        function open(show) {
          panel.hidden = !show;
          toggle.setAttribute("aria-expanded", String(show));
          if (show) mount(panel);
        }
        toggle.addEventListener("click", function () { open(panel.hidden); });
        doc.addEventListener("click", function (event) {
          if (!panel.hidden && event.target !== toggle && !panel.contains(event.target)) open(false);
        });
        header.appendChild(toggle);
        header.appendChild(panel);
      });
      return true;
    }
    if (attach()) return;
    var observer = new win.MutationObserver(function () {
      if (attach()) observer.disconnect();
    });
    observer.observe(app, { childList: true, subtree: true });
  }

  var style = doc.createElement("link");
  style.rel = "stylesheet";
  style.href = "/npdev-push.css";
  doc.head.appendChild(style);

  win.NPDevPush = { mount: mount, signOut: signOut };
  sync();
  mountExperience();
})(window, document);
