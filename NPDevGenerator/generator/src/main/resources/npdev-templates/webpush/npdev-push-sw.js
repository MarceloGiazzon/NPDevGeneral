/*
 * NPDev web push worker. It shows notices and opens the app when one is tapped, nothing else: it controls no page and
 * caches nothing (it is registered under /npdev-push/, apart from the offline shell's npdev-sw.js).
 */
"use strict";

// Only a path on this same application; anything else opens the start page.
function safeLink(link, origin) {
  if (typeof link !== "string" || link.charAt(0) !== "/" || link.charAt(1) === "/" || /[\\\u0000-\u001f\u007f]/.test(link)) {
    return "/";
  }
  try {
    return new URL(link, origin).origin === origin ? link : "/";
  } catch (notAnAddress) {
    return "/";
  }
}

self.addEventListener("install", function () {
  self.skipWaiting();
});

self.addEventListener("push", function (event) {
  var data = {};
  try {
    data = (event.data && event.data.json()) || {};
  } catch (notJson) {
    data = {};
  }
  // The title only: a lock screen is not private.
  event.waitUntil(self.registration.showNotification(String(data.title || self.location.host), {
    tag: data.id ? String(data.id) : undefined,
    icon: "/npdev-icon-192.png",
    data: { link: safeLink(data.link, self.location.origin) }
  }));
});

self.addEventListener("notificationclick", function (event) {
  event.notification.close();
  var link = safeLink(event.notification.data && event.notification.data.link, self.location.origin);
  event.waitUntil(self.clients.matchAll({ type: "window", includeUncontrolled: true }).then(function (windows) {
    var wanted = new URL(link, self.location.origin).href;
    for (var i = 0; i < windows.length; i++) {
      if (windows[i].url === wanted) return windows[i].focus();
    }
    return self.clients.openWindow(link);
  }));
});
