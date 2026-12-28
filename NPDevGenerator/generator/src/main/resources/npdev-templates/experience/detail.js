// Archetype "detail": one row as label/value pairs plus its actions. The row comes from the id in the URL
// (#/<screen>/<id>) or, without one, from the screen's `pick` (first | latest | only).
import { card, cellValue, emptyCard, formatValue, h, selectFields, valueNode } from "./core.js";
import { renderActions } from "./actions.js";
import { resolveRow } from "./api.js";
import { rowMap } from "./map.js";

export function rowView(ctx, row) {
  const list = h("dl", { class: "fields" });
  for (const field of selectFields(ctx.screen)) {
    const shown = formatValue(cellValue(row, field, ctx.user), field);
    list.appendChild(h("div", { class: "field" }, h("dt", { text: field.label }),
      h("dd", null, shown.href ? h("a", { href: shown.href, target: "_blank", rel: "noopener", text: shown.text }) : valueNode(shown))));
  }
  const actions = renderActions(ctx, ctx.screen.actions, { scope: () => ({ row }) });
  // a `map` on the screen (status/detail): the row's own position, one marker (Leaflet loads only now)
  const map = ctx.screen.map && ctx.screen.map.lat ? rowMap(ctx, ctx.screen.map, [row]) : null;
  return h("section", { class: "panel" }, map, list, actions, anonymiseAction(ctx, row));
}

// LGPD/GDPR: "Anonymise personal data", the same screen the back office uses (/npdev-business-ui/privacy.js). The server
// lets only an ADMIN or SUPERUSER of the workspace run it (PrivacyController), so only they are offered it.
function anonymiseAction(ctx, row) {
  const concept = ctx.screen.anonymiseConcept;
  const privacy = typeof window === "undefined" ? null : window.NPDevPrivacy;
  const roles = (ctx.user && ctx.user.roles) || [];
  const id = row[ctx.screen.idField];
  if (!concept || !privacy || id == null || !(roles.includes("ADMIN") || roles.includes("SUPERUSER"))) return null;
  // what the administrator calls the record: its first name-like value (the dialog shows the id when there is none)
  const name = ["displayName", "name", "title", "fullName", "code"].concat(ctx.screen.fields || [])
    .map((key) => row[key]).find((value) => typeof value === "string" && value.trim());
  return h("div", { class: "actions" }, h("button", {
    type: "button", class: "btn danger", text: NPDevI18n.t("privacy.action.open", "Anonymise personal data"),
    onclick: () => privacy.open({
      concept, id: String(id), name,
      headers: () => ctx.api.headers(false),
      manifest: () => ctx.api.get("/npdev-business-ui/generated-ui-manifest.json").catch(() => null),
      authMode: () => ctx.api.get("/api/auth/mode").then((body) => String((body && body.mode) || "").toLowerCase()).catch(() => ""),
      onDone: () => ctx.reload(),
    }),
  }));
}

export async function render(ctx, defaultPick) {
  const row = await resolveRow(ctx.api, ctx.screen, ctx.id, ctx.user, defaultPick);
  if (row === undefined) { ctx.root.appendChild(card("empty", null, NPDevI18n.t("experience.detail.selectRow", "Select a row to see its details."))); return; }
  if (row === null) { ctx.root.appendChild(emptyCard(ctx.screen)); return; }
  ctx.root.appendChild(rowView(ctx, row));
}
