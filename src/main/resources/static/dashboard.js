"use strict";

const REFRESH_MS = 3000;
const LABELS = {
  PENDING: "Waiting", IN_PROGRESS: "Sending", SUCCEEDED: "Delivered", DEAD: "Dead",
  FAILED: "Failed", ABANDONED: "Interrupted",
};
const $ = (id) => document.getElementById(id);

let authorization = null; // memory only, never saved in the browser; stays null for demo visitors
let tab = "events";
let page = 0;
let selected = null;
let shown = {}; // last data drawn, so an unchanged refresh does not redraw
let timer;

/** Builds an element. Text is always added as text, never as HTML, because event data comes from outside. */
function el(tag, attributes, ...children) {
  const node = document.createElement(tag);
  for (const [name, value] of Object.entries(attributes ?? {})) {
    if (name === "onclick") node.addEventListener("click", value);
    else if (value !== null) node.setAttribute(name, value);
  }
  node.append(...children.filter((child) => child !== null));
  return node;
}

const time = (value) => new Date(value).toLocaleString();
const state = (status) => el("span", { class: `state ${status}` }, LABELS[status]);

function say(text) {
  $("message").textContent = text ?? "";
  $("message").hidden = !text;
}

async function api(path, options = {}) {
  const response = await fetch(path, { ...options, headers: authorization ? { authorization } : {} });
  if (response.ok) return response.status === 202 ? null : response.json();
  const problem = await response.json().catch(() => ({}));
  const error = new Error(problem.detail ?? `The server answered ${response.status}`);
  error.status = response.status;
  throw error;
}

function logOut(reason) {
  clearTimeout(timer);
  authorization = null;
  selected = null;
  page = 0;
  shown = {};
  $("list").replaceChildren();
  showDeadCount(0);
  $("detail").replaceChildren();
  for (const id of ["board", "tabs", "logout"]) $(id).hidden = true;
  $("login").hidden = false;
  say(reason);
  $("password").focus();
}

function showDeadCount(count) {
  $("dead-tab").textContent = count ? `Dead letters (${count})` : "Dead letters";
}

/** Redraws only when the data changed, and puts keyboard focus back where it was. */
function draw(id, data, build) {
  const json = JSON.stringify(data);
  if (shown[id] === json) return;
  shown[id] = json;
  const focused = document.activeElement?.dataset.key;
  $(id).replaceChildren(...build());
  if (focused) $(id).querySelector(`[data-key="${CSS.escape(focused)}"]`)?.focus();
}

function row(eventId, key, title, status, note) {
  return el("button", {
    type: "button", class: "row", "data-key": key, "aria-current": eventId === selected ? "true" : null,
    onclick: () => { selected = eventId; refresh(); },
  }, el("code", {}, title), status, el("span", { class: "soft" }, note));
}

function eventRow(event) {
  const counts = [["DEAD", event.dead], ["IN_PROGRESS", event.inProgress], ["PENDING", event.pending],
    ["SUCCEEDED", event.succeeded]].filter(([, count]) => count > 0);
  const total = counts.reduce((sum, [, count]) => sum + count, 0);
  const status = el("span", {});
  counts.forEach(([name, count], i) => status.append(i ? ", " : "",
    el("span", { class: `state ${name}` }, total > 1 ? `${count} ${LABELS[name].toLowerCase()}` : LABELS[name])));
  if (!total) status.append(el("span", { class: "soft" }, "No destination"));
  return row(event.id, event.id, event.externalId, status, `${event.source}, ${time(event.receivedAt)}`);
}

const deadRow = (delivery) => row(delivery.eventId, delivery.id, delivery.externalId, state(delivery.status),
  `${delivery.url}: ${delivery.lastError ?? "no error recorded"}`);

function slots(delivery) {
  const current = delivery.attempts.filter((attempt) => attempt.run === delivery.run);
  return el("ol", { class: "slots", "aria-label": `${current.length} of 8 attempts used` },
    ...Array.from({ length: 8 }, (_, i) => {
      const attempt = current[i];
      return el("li", { class: attempt?.outcome ?? "none",
        title: attempt ? `Attempt ${i + 1}: ${LABELS[attempt.outcome]}` : `Attempt ${i + 1}: not used` },
      el("span", {}, attempt?.httpStatus ? String(attempt.httpStatus) : String(i + 1)));
    }));
}

function attemptTable(attempts) {
  if (!attempts.length) return el("p", { class: "soft" }, "No attempts yet.");
  return el("table", {},
    el("thead", {}, el("tr", {}, ...["Run", "Attempt", "Started", "Result", "Details"].map((name) =>
      el("th", { scope: "col" }, name)))),
    el("tbody", {}, ...attempts.toReversed().map((attempt) => el("tr", {},
      el("td", {}, String(attempt.run)), el("td", {}, String(attempt.attemptNo)), el("td", {}, time(attempt.startedAt)),
      el("td", {}, state(attempt.outcome)),
      el("td", {}, attempt.error ?? (attempt.httpStatus ? `HTTP ${attempt.httpStatus}` : ""))))));
}

async function replay(event, delivery) {
  event.currentTarget.disabled = true;
  try {
    await api(`/api/deliveries/${delivery.id}/replay`, { method: "POST" });
    say("Replay started. The destination will receive the same webhook-id again.");
  } catch (error) {
    say(error.message);
  }
  shown.detail = null;
  refresh();
}

function deliveryBlock(delivery) {
  const finished = delivery.status === "SUCCEEDED" || delivery.status === "DEAD";
  return el("article", { class: "delivery" },
    el("header", {},
      el("div", {}, el("h3", {}, el("code", {}, delivery.url)), state(delivery.status),
        delivery.nextAttemptAt ? el("span", { class: "soft" }, `, next attempt ${time(delivery.nextAttemptAt)}`) : null),
      el("button", { type: "button", class: "primary", "data-key": `replay-${delivery.id}`,
        disabled: finished ? null : "", onclick: (event) => replay(event, delivery) }, "Replay")),
    slots(delivery), attemptTable(delivery.attempts));
}

function detail(event) {
  if (!event) return [el("p", { class: "soft" }, "Select an event to see its deliveries and attempts.")];
  return [
    el("h2", {}, event.externalId),
    el("p", { class: "soft" }, `From ${event.source}, received ${time(event.receivedAt)}, ${event.bodyBytes} bytes`,
      event.contentType ? `, ${event.contentType}` : ""),
    ...(event.deliveries.length ? event.deliveries.map(deliveryBlock)
      : [el("p", {}, "This source had no destination when the event arrived, so there was nowhere to send it.")]),
  ];
}

async function refresh() {
  clearTimeout(timer);
  const wanted = { tab, page, selected, authorization };
  const stale = () => wanted.tab !== tab || wanted.page !== page || wanted.selected !== selected
    || wanted.authorization !== authorization;
  try {
    const [stats, list, event] = await Promise.all([
      api("/api/stats"),
      api(tab === "events" ? `/api/events?page=${page}` : `/api/deliveries?status=DEAD&page=${page}`),
      selected ? api(`/api/events/${selected}`) : null,
    ]);
    if (stale()) return; // the user has moved on, and that click started its own refresh
    showDeadCount(stats.dead);
    draw("list", { tab, selected, list }, () => list.items.length
      ? list.items.map(tab === "events" ? eventRow : deadRow)
      : [el("p", { class: "empty" }, tab === "events"
        ? "No events yet. Create a source, add a destination, then send a signed event to /ingest/{sourceId}."
        : "No dead letters. A delivery appears here after 8 failed attempts.")]);
    draw("detail", { event }, () => detail(event));
    $("newer").disabled = page === 0;
    $("older").disabled = !list.hasNext;
    if ($("message").dataset.offline) {
      delete $("message").dataset.offline;
      say();
    }
  } catch (error) {
    if (stale()) return;
    if (error.status === 401) return logOut("Your login is no longer valid.");
    $("message").dataset.offline = "true";
    say(error.status ? error.message : "Cannot reach the server. Trying again.");
  }
  clearTimeout(timer);
  timer = setTimeout(refresh, REFRESH_MS);
}

function openBoard() {
  $("login").hidden = true;
  $("board").hidden = $("tabs").hidden = false;
  $("logout").hidden = !authorization;
  refresh();
}

$("login-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const bytes = new TextEncoder().encode(`${$("username").value}:${$("password").value}`);
  authorization = `Basic ${btoa(String.fromCharCode(...bytes))}`;
  try {
    await api("/api/events?size=1");
  } catch (error) {
    authorization = null;
    say(error.status === 401 ? "Wrong username or password." : "Cannot reach the server.");
    return;
  }
  $("password").value = "";
  say();
  openBoard();
});
$("tabs").addEventListener("click", (event) => {
  if (!event.target.dataset.tab) return;
  tab = event.target.dataset.tab;
  page = 0;
  for (const button of $("tabs").children) button.setAttribute("aria-pressed", String(button.dataset.tab === tab));
  say();
  refresh();
});
$("logout").addEventListener("click", () => logOut());
$("newer").addEventListener("click", () => { page--; refresh(); });
$("older").addEventListener("click", () => { page++; refresh(); });

// Only a relay in demo mode answers this without a login.
api("/api/events?size=1").then(() => {
  if (authorization) return; // someone logged in while we were asking
  say("This is a public demo. Open Dead letters, choose one and press Replay.");
  openBoard();
}, () => {});
