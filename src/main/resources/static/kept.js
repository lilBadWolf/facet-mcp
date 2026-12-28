// The dashboard's other tabs: what the server keeps, to look through and change. People and voices
// (/faces, /voices), memories, notes and reminders (/dashboard/..., KeptController), rooms (/rooms).
// Pictures and recordings are fetched with the key in a header, never in an address.
import { cardLayout } from "./cards.js";

const $ = (id) => document.getElementById(id);
export const TABS = ["overview", "people", "memories", "notes", "reminders", "rooms"];

export function keptTabs({ call, file, el, plural, ago }) {
  let tab = "overview", people = [], notFaces = [], openPerson = null, mems = { shared: [], own: {} }, notes = [], note = null,
    reminders = [], reminder = null, rooms = [], layouts = {}, turn = 0;
  const openOwn = new Set(), pictures = new Map();
  const button = (text, onclick, cls = "", title = "") => Object.assign(el("button", cls, text), { type: "button", onclick, title });
  const when = (t) => t ? new Date(t).toLocaleString([], { month: "short", day: "numeric", hour: "numeric", minute: "2-digit" }) : "";
  const called = (id) => id.split(/[-_ ]+/).map((w) => w && w[0].toUpperCase() + w.slice(1)).join(" ");
  const empty = (text) => el("li", "muted", text);
  const names = () => people.filter((p) => p.name).map((p) => p.name).sort((a, b) => a.localeCompare(b));

  function say(text, bad = false) {
    const s = $(`${tab}-said`);
    s.textContent = text || "";
    s.classList.toggle("bad", bad);
  }
  // Does one thing, says how it went, and shows what's there now. True when it worked.
  async function act(fn) {
    let r, failed = null;
    try { r = await fn(); } catch (e) { failed = e.key ? "That needs the admin key." : e.message || "The server isn't answering."; }
    const ok = !failed && r?.ok !== false;
    if (ok) await load();
    say(failed || r?.said, !ok);
    return ok;
  }

  function picture(path, alt = "") {
    const img = Object.assign(el("img"), { alt });
    if (!pictures.has(path)) pictures.set(path, file(path).then((b) => URL.createObjectURL(b)).catch(() => { pictures.delete(path); return ""; }));
    pictures.get(path).then((url) => { if (url) img.src = url; });
    return img;
  }
  function recording(path) {
    const box = el("span", "sound");
    box.append(button("Play", async () => {
      try {
        const a = Object.assign(el("audio"), { controls: true, src: URL.createObjectURL(await file(path)) });
        box.replaceChildren(a);
        a.play().catch(() => {});
      } catch { say("That recording couldn't be fetched.", true); }
    }));
    return box;
  }

  // ---- people -------------------------------------------------------------------------------------
  async function loadPeople() {
    const [faces, voices, not] = await Promise.all([call("faces"), call("voices"), call("faces/not")]);
    people = faces.people.map((p) => ({ ...p, key: `f${p.id}`, voice: null }));
    for (const v of voices.voices) {                          // a named voice joins the face with its name
      const p = v.name && people.find((x) => x.name?.toLowerCase() === v.name.toLowerCase());
      if (p) p.voice = v;
      else people.push({ key: `v${v.id}`, id: null, name: v.name, shots: [], cover: 0, seen: v.heard, first: v.first, last: v.last, voice: v });
    }
    notFaces = not.not;
    $("people-off").textContent = [!faces.ready && "Face recognition isn't running on this server.", !voices.ready && "Voice recognition isn't running on this server."].filter(Boolean).join(" ");
    $("people-off").hidden = !$("people-off").textContent;
  }
  const face = (p) => p.id != null && p.cover > 0 ? picture(`faces/${p.id}/${p.cover}.jpg`) : el("span", "nopic", p.id == null ? "Voice only" : "No picture");
  function personTile(p) {
    const b = button("", () => { openPerson = p.key; showPeople(); $("person").closest(".card").scrollIntoView({ block: "nearest" }); }, "person" + (p.key === openPerson ? " on" : ""));
    b.setAttribute("aria-pressed", String(p.key === openPerson));
    b.append(face(p), el("strong", "", p.name || "Who is this?"),
      el("span", "muted", [p.shots.length && plural(p.shots.length, "picture"), p.voice && "voice", p.last && ago(p.last)].filter(Boolean).join(", ")));
    const li = el("li");
    li.append(b);
    return li;
  }
  function showPeople() {
    const known = people.filter((p) => p.name).sort((a, b) => a.name.localeCompare(b.name)), waiting = people.filter((p) => !p.name);
    $("known").replaceChildren(...(known.length ? known.map(personTile) : [empty("Nobody yet. A Facet learns someone's face or voice when they're introduced, or add a picture.")]));
    $("waiting").replaceChildren(...waiting.map(personTile));
    $("waiting").closest(".card").hidden = !waiting.length;
    $("notfaces").closest(".card").hidden = !notFaces.length;
    $("notfaces").replaceChildren(...notFaces.map((n) => {
      const li = el("li", "shot");
      li.append(n.picture ? picture(`faces/not/${n.id}.jpg`) : el("span", "nopic", "No picture"), el("span", "muted", when(n.at)),
        button("It is a face", () => act(() => call(`faces/not/${n.id}`, "DELETE"))));
      return li;
    }));
    $("names").replaceChildren(...names().map((n) => new Option(n)));
    showPerson(people.find((p) => p.key === openPerson));
  }
  function showPerson(p) {
    if (!p) { openPerson = null; $("person").replaceChildren(el("p", "muted", "Pick somebody to see their pictures, voice and memories, or to change their name.")); return; }
    const name = Object.assign(el("input"), { id: "person-name", value: p.name || "", maxLength: 40, placeholder: "Their name", autocomplete: "off" });
    name.setAttribute("list", "names");
    name.setAttribute("aria-label", "Name");
    const form = el("form", "line");
    form.append(name, el("button", "", p.name ? "Rename" : "Save the name"));
    form.onsubmit = (e) => {
      e.preventDefault();
      const n = name.value.trim(), other = people.find((x) => x !== p && x.name?.toLowerCase() === n.toLowerCase());
      if (!n || n === p.name) return;
      if (other && !confirm(`Is this the same person as ${other.name}? The two become one, and that can't be undone.`)) return;
      act(() => call(p.id != null ? `faces/${p.id}` : `voices/${p.voice.id}`, "POST", { name: n })).then((ok) => {
        if (ok) { openPerson = people.find((x) => x.name?.toLowerCase() === n.toLowerCase())?.key || openPerson; showPeople(); }
      });
    };
    const shots = el("ul", "tiles");
    shots.append(...p.shots.map((s) => {
      const li = el("li", "shot");
      li.append(s.file > 0 ? picture(`faces/${p.id}/${s.file}.jpg`) : el("span", "nopic", "No picture"), el("span", "muted", [when(s.at), s.from].filter(Boolean).join(", ")));
      if (s.file > 0) li.append(
        button("Someone else", () => { const n = prompt("Who is in this picture?")?.trim(); if (n) act(() => call(`faces/${p.id}/${s.file}/move`, "POST", { name: n })); }),
        button("Not a face", () => { if (confirm("Ignore this, and whatever looks like it, from now on?")) act(() => call(`faces/${p.id}/${s.file}/notface`, "POST")); }),
        button("Remove", () => { if (confirm(p.shots.length > 1 ? "Remove this picture?" : "This is the only picture. Removing it forgets the face too. Remove it?")) act(() => call(`faces/${p.id}/${s.file}`, "DELETE")); }, "danger"));
      return li;
    }));
    const clips = el("ul", "list");
    clips.append(...(p.voice?.clips || []).map((c) => {
      const li = el("li"), d = el("div");
      d.append(recording(`voices/clips/${c.id}.wav`), el("div", "muted", [when(c.at), c.from, `${c.secs} s`].filter(Boolean).join(", ")));
      li.append(d, button("Remove", () => { if (confirm("Remove this recording?")) act(() => call(`voices/clips/${c.id}`, "DELETE")); }, "danger"));
      return li;
    }));
    const parts = [form, el("p", "muted", `${p.id != null ? "Seen" : "Heard"} ${plural(p.seen, "time")}. First ${when(p.first)}, last ${when(p.last)}.`)];
    if (p.shots.length) parts.push(el("h3", "", "Pictures"), shots);
    if (p.voice) parts.push(el("h3", "", "Voice"), clips);
    if (p.name) {
      const about = mems.shared.filter((m) => m.about?.toLowerCase() === p.name.toLowerCase()), list = el("ul", "list");
      list.append(...(about.length ? about.map((m) => memoryRow(m, false)) : [empty("Nothing yet.")]));
      parts.push(el("h3", "", "What the Facets remember"), list);
    }
    const all = [p.id != null && "face and pictures", p.voice && "voice"].filter(Boolean).join(", and their ");
    parts.push(button(p.name ? `Forget ${p.name}` : "Forget them", async () => {
      if (!confirm(`Forget ${p.name || "this person"}'s ${all}? That can't be undone. What the Facets remember about them stays, under Memories.`)) return;
      await act(async () => {
        if (p.id != null) await call(`faces/${p.id}`, "DELETE");
        if (p.voice) await call(`voices/${p.voice.id}`, "DELETE");
        return { ok: true, said: `Forgot ${p.name || "them"}.` };
      });
    }, "danger"));
    $("person").replaceChildren(...parts);
  }
  async function smaller(blob) {                              // at most 1280 px, as a JPEG
    const img = await createImageBitmap(blob), k = Math.min(1, 1280 / Math.max(img.width, img.height));
    const c = Object.assign(el("canvas"), { width: Math.round(img.width * k), height: Math.round(img.height * k) });
    c.getContext("2d").drawImage(img, 0, 0, c.width, c.height);
    return new Promise((ok) => c.toBlob(ok, "image/jpeg", 0.9));
  }
  $("person-add").onsubmit = (e) => {
    e.preventDefault();
    const files = [...$("person-files").files], name = $("person-new").value.trim();
    if (!files.length) return say("Choose a picture first.", true);
    act(async () => {
      const said = [];
      for (const f of files) {
        let r;
        try { r = await call(`faces/enroll?${new URLSearchParams({ from: "added on the dashboard", ...(name && { name }) })}`, "POST", await smaller(f)); }
        catch (err) { said.push(`${f.name}: ${err.name === "InvalidStateError" ? "that isn't a picture." : err.message}`); continue; }
        said.push(r.ask ? `${r.said} Type their name and add it again.` : r.said);
        if (r.added) $("person-files").value = "";
      }
      return { said: [...new Set(said)].join(" ") };
    });
  };

  // ---- memories -----------------------------------------------------------------------------------
  async function loadMemories() { mems = await call("dashboard/memories"); }
  function memoryRow(m, withAbout = true) {
    const li = el("li"), d = el("div"), text = el("div", m.kind === "old" ? "was" : "", m.text), buttons = el("span", "buttons");
    d.append(text, el("div", "muted", [withAbout && m.about && `About ${m.about}`, m.kind === "old" && "No longer true", m.persona && !m.kind && "Told in confidence",
      m.kind === "keep" && "Kept for good", m.kind === "moment" && "Fades after two months", m.place, m.created].filter(Boolean).join(", ")));
    if (m.kind === "keep" || m.kind === "moment") buttons.append(button(m.kind === "keep" ? "Let it fade" : "Keep", () => {
      if (m.kind === "keep" && Date.now() - Date.parse(m.created) > 60 * 864e5 && !confirm("This one is over two months old, so it will be gone by tomorrow. Let it fade?")) return;
      act(() => call(`memories/${m.id}`, "POST", { keep: m.kind !== "keep", was: m.text }));
    }));
    if (m.kind !== "old") buttons.append(button("Edit", () => {
      const form = el("form", "edit"), box = Object.assign(el("textarea"), { value: m.text, maxLength: 300, rows: 3 });
      box.setAttribute("aria-label", "The memory");
      const stop = () => { form.remove(); d.hidden = buttons.hidden = false; };
      form.append(box, el("button", "", "Save"), button("Cancel", stop));
      form.onkeydown = (e) => { if (e.key === "Escape") stop(); };
      form.onsubmit = (e) => {
        e.preventDefault();
        const t = box.value.replace(/\s+/g, " ").trim();
        if (!t || t === m.text) return stop();
        act(() => call(`memories/${m.id}`, "POST", { text: t, was: m.text }));
      };
      d.hidden = buttons.hidden = true;
      li.append(form);
      box.focus();
    }));
    buttons.append(button("Forget", () => { if (confirm(`Forget this?\n\n${m.text}`)) act(() => call(`memories/${m.id}`, "DELETE")); }, "danger"));
    li.append(d, buttons);
    return li;
  }
  function showMemories() {
    const q = $("memory-find").value.trim().toLowerCase(), who = $("memory-who").value;
    const fits = (m) => !q || `${m.text} ${m.about || ""} ${m.place || ""}`.toLowerCase().includes(q);
    const abouts = [...new Set(mems.shared.map((m) => m.about).filter(Boolean))].sort((a, b) => a.localeCompare(b));
    $("memory-who").replaceChildren(new Option("About anyone", ""), ...abouts.map((a) => new Option(`About ${a}`, a)), new Option("About nobody in particular", "-"));
    $("memory-who").value = [...$("memory-who").options].some((o) => o.value === who) ? who : "";
    const w = $("memory-who").value, list = mems.shared.filter((m) => fits(m) && (!w || (w === "-" ? !m.about : m.about === w)));
    $("shared").replaceChildren(...(list.length ? list.map((m) => memoryRow(m)) : [empty(mems.shared.length ? "Nothing matches." : "Nothing yet. The Facets add what they learn, or add something here.")]));
    const own = Object.keys(mems.own).sort();
    $("own").replaceChildren(...(own.length ? own.map((id) => {
      const some = mems.own[id].filter(fits), box = Object.assign(el("details"), { open: openOwn.has(id) || !!q && some.length > 0 }), ul = el("ul", "list");
      box.ontoggle = () => { if (!$("memory-find").value) box.open ? openOwn.add(id) : openOwn.delete(id); layouts.memories?.pack(); };
      ul.append(...(some.length ? some.map((m) => memoryRow(m)) : [empty("Nothing matches.")]));
      box.append(el("summary", "", `${called(id)} (${some.length})`), ul);
      return box;
    }) : [el("p", "muted", "Nothing yet. Each character keeps its own diary of what you talk about.")]));
    const to = $("memory-for"), was = to.value;
    to.replaceChildren(new Option("Everyone", ""), ...own.map((id) => new Option(`Only ${called(id)}`, id)));
    to.value = own.includes(was) ? was : "";
    $("names").replaceChildren(...[...new Set([...names(), ...abouts])].map((n) => new Option(n)));
    layouts.memories?.pack();
  }
  $("memory-find").oninput = $("memory-who").onchange = showMemories;
  $("memory-add").onsubmit = (e) => {
    e.preventDefault();
    const text = $("memory-text").value.trim(), about = $("memory-about").value.trim(), persona = $("memory-for").value;
    if (!text) return;
    act(async () => {
      const r = persona ? await call("memories", "POST", { text, about, persona, keep: true }) : await call("dashboard/memories", "POST", { text, about });
      return { ...r, ok: /^(Remembered|Noted)/.test(r.said) };
    }).then((ok) => { if (ok) $("memory-text").value = ""; });
  };

  // ---- notes --------------------------------------------------------------------------------------
  async function loadNotes() { notes = await call("dashboard/notes"); }
  const noteChanged = () => note && ($("note-title").value !== note.title || $("note-text").value !== note.text);
  const leaveNote = () => !noteChanged() || confirm("Leave this note without saving your changes?");
  function openNote(n) {
    note = n;
    $("note-title").value = n.title;
    $("note-text").value = n.text;
    $("note-newer").hidden = true;
    showNotes();
  }
  function showNotes() {
    if (note?.id && !noteChanged()) {                         // a Facet added to it since: show that
      const now = notes.find((n) => n.id === note.id);
      if (!now) note = null;
      else if (now.modified !== note.modified) { note = now; $("note-title").value = now.title; $("note-text").value = now.text; }
    }
    const q = $("note-find").value.trim().toLowerCase(), list = notes.filter((n) => !q || `${n.title} ${n.text}`.toLowerCase().includes(q));
    $("notelist").replaceChildren(...(list.length ? list.map((n) => {
      const li = el("li"), b = button("", () => { if (n.id !== note?.id && leaveNote()) { say(""); openNote(n); } }, "pick" + (n.id === note?.id ? " on" : ""));
      b.append(el("strong", "", n.title), el("span", "muted", `Changed ${ago(n.modified)}`));
      li.append(b);
      return li;
    }) : [empty(notes.length ? "Nothing matches." : "No notes yet. Ask a Facet to write something down, or start one here.")]));
    $("note-form").hidden = !note;
    $("note-none").hidden = !!note;
    $("note-delete").hidden = !note?.id;
    layouts.notes?.pack();
  }
  $("note-find").oninput = showNotes;
  $("note-new").onclick = () => { if (leaveNote()) { say(""); openNote({ id: null, title: "", text: "" }); $("note-title").focus(); } };
  $("note-form").onsubmit = async (e) => {
    e.preventDefault();
    const mine = { title: $("note-title").value, text: $("note-text").value };
    let r;
    try { r = await call("dashboard/notes", "POST", { ...(note.id && { id: note.id, seen: note.modified }), ...mine }); } catch (err) { return say(err.message, true); }
    if (r.ok) {
      await loadNotes();
      openNote(r.note);
    } else if (r.note) {                                      // changed since it was opened here
      $("note-newer").hidden = false;
      $("note-theirs").textContent = r.note.text;
      $("note-take").onclick = () => { openNote(r.note); say(""); };
      $("note-mine").onclick = () => { note = { ...r.note, text: note.text, title: note.title }; $("note-newer").hidden = true; $("note-form").requestSubmit(); };
      layouts.notes?.pack();
    }
    say(r.said, !r.ok);
  };
  $("note-delete").onclick = () => {
    if (!confirm(`Delete the note ${note.title}? That can't be undone.`)) return;
    const id = note.id;
    act(async () => { const r = await call(`dashboard/notes?${new URLSearchParams({ id })}`, "DELETE"); if (r.ok) note = null; return r; });
  };

  // ---- reminders ----------------------------------------------------------------------------------
  async function loadReminders() { reminders = await call("dashboard/reminders"); }
  const local = (ms) => { const d = new Date(ms); return new Date(ms - d.getTimezoneOffset() * 60000).toISOString().slice(0, 16); };
  function editReminder(r) {
    reminder = r;
    $("reminder-text").value = r?.text || "";
    $("reminder-when").value = r ? local(r.due) : "";
    $("reminder-where").value = r?.where || "";
    $("reminder-save").textContent = r ? "Save" : "Set it";
    $("reminder-title").textContent = r ? "Change a reminder" : "New reminder";
    $("reminder-stop").hidden = !r;
  }
  function showReminders() {
    $("reminderlist").replaceChildren(...(reminders.length ? reminders.map((r) => {
      const li = el("li"), d = el("div"), b = el("span", "buttons");
      d.append(el("div", "", r.text), el("div", r.due < Date.now() ? "warn" : "muted",
        [new Date(r.due).toLocaleString([], { weekday: "long", month: "short", day: "numeric", hour: "numeric", minute: "2-digit" }), r.where && `said in: ${r.where}`, r.due < Date.now() && "waiting for a Facet to say it"].filter(Boolean).join(", ")));
      b.append(button("Edit", () => { say(""); editReminder(r); $("reminder-text").focus(); }),
        button("Cancel it", () => { if (confirm(`Cancel this reminder?\n\n${r.text}`)) act(async () => { const x = await call(`dashboard/reminders/${r.id}`, "DELETE"); if (x.ok && reminder?.id === r.id) editReminder(null); return x; }); }, "danger"));
      li.append(d, b);
      return li;
    }) : [empty("None set. Say \"remind me at six to take the bread out\", or set one here.")]));
    layouts.reminders?.pack();
  }
  $("reminder-form").onsubmit = (e) => {
    e.preventDefault();
    // The time as this browser means it, wherever the server is.
    const at = $("reminder-when").value, kept = reminder && at === local(reminder.due);
    act(() => call("dashboard/reminders", "POST", { text: $("reminder-text").value.trim(), where: $("reminder-where").value.trim(),
      ...(!kept && { when: new Date(at).toISOString() }), ...(reminder && { id: reminder.id, was: reminder.text }) })).then((ok) => { if (ok) editReminder(null); });
  };
  $("reminder-stop").onclick = () => { editReminder(null); say(""); };

  // ---- rooms --------------------------------------------------------------------------------------
  async function loadRooms() { rooms = await call("rooms"); }
  function showRooms() {
    $("roomlist").replaceChildren(...(rooms.length ? rooms.map((c) => {
      const li = el("li"), d = el("div"), label = el("label", "switch"), box = Object.assign(el("input"), { type: "checkbox", checked: c.on });
      box.onchange = () => {
        if (!box.checked && !confirm(`Stop looking with ${c.camera}? What it remembers is forgotten.`)) { box.checked = true; return; }
        act(() => call("rooms", "POST", { camera: c.camera, on: box.checked })).then((ok) => { if (!ok) showRooms(); });
      };
      label.append(box, el("strong", "", c.camera));
      d.append(label, el("div", "muted", [c.room || "No room set", !c.here && "not on the network now", c.on ? (c.at ? `last look ${ago(c.at)}` : "hasn't looked yet") : "off, so it remembers nothing"].filter(Boolean).join(", ")));
      if (c.summary) d.append(el("p", "", c.summary));
      if (c.things?.length) d.append(el("p", "muted", `Things it saw: ${c.things.join(", ")}`));
      if (c.note) d.append(el("p", "warn", c.note));
      li.append(d);
      if (c.on && c.here) li.append(button("Look now", () => { say("Looking…"); act(() => call("rooms/look", "POST", { camera: c.camera })); }));
      return li;
    }) : [empty("No cameras on the network.")]));
    layouts.rooms?.pack();
  }

  // ---- the tabs themselves ------------------------------------------------------------------------
  const LOAD = { people: () => Promise.all([loadPeople(), loadMemories()]), memories: () => Promise.all([loadMemories(), loadPeople().catch(() => {})]),
    notes: loadNotes, reminders: loadReminders, rooms: loadRooms };
  const SHOW = { people: showPeople, memories: showMemories, notes: showNotes, reminders: showReminders, rooms: showRooms };
  const SUMS = {
    people: { known: () => names().join(", "), waiting: () => people.filter((p) => !p.name).length, person: () => people.find((p) => p.key === openPerson)?.name, notfaces: () => notFaces.length },
    memories: { shared: () => mems.shared.length, own: () => Object.values(mems.own).flat().length },
    notes: { notelist: () => notes.length, note: () => note?.title }, reminders: { reminderlist: () => reminders.length }, rooms: { rooms: () => rooms.filter((r) => r.on).length + " on" },
  };
  async function load() {
    const mine = ++turn, t = tab;
    if (!LOAD[t]) return;
    await LOAD[t]();
    if (mine === turn && t === tab) SHOW[t]();
  }
  // Not while something is being typed or changed here: it would be drawn over.
  const busy = () => { const p = $(`tab-${tab}`); return !!p.querySelector("form.edit") || p.contains(document.activeElement) && document.activeElement.matches("input:not([type=checkbox]), textarea, select") || !!p.querySelector("audio"); };
  async function refresh() {
    if (tab === "overview" || busy()) return;
    try { await load(); } catch (e) { if (e.key) throw e; say(e.message || "The server isn't answering.", true); }
  }
  function open(to) {
    if (!TABS.includes(to)) to = "overview";
    if (tab === "notes" && to !== "notes" && !leaveNote()) { history.replaceState(null, "", "#notes"); return false; }
    if (tab === "notes" && to !== "notes" && noteChanged()) note = null;
    tab = to;
    for (const t of TABS) {
      $(`tab-${t}`).hidden = t !== tab;
      const a = document.querySelector(`nav a[href="#${t}"]`);
      if (t === tab) a.setAttribute("aria-current", "page"); else a.removeAttribute("aria-current");
    }
    if (tab !== "overview") {
      layouts[tab] ||= cardLayout(`facet-mcp.cards.${tab}`, null, SUMS[tab], $(`tab-${tab}`).querySelector(".grid"));
      say("");
      layouts[tab].pack();
    }
    return true;
  }
  editReminder(null);
  addEventListener("beforeunload", (e) => { if (noteChanged()) e.preventDefault(); });
  return { open, refresh, load, tab: () => tab, reset: () => layouts[tab]?.reset(), clear() {      // signed out: nothing stays on the page
    people = []; notFaces = []; mems = { shared: [], own: {} }; notes = []; note = null; reminders = []; rooms = []; turn++;
    for (const u of pictures.values()) u.then((x) => x && URL.revokeObjectURL(x));
    pictures.clear();
    $("note-title").value = $("note-text").value = $("note-theirs").textContent = "";
    editReminder(null);
    for (const f of Object.values(SHOW)) f();
  } };
}
