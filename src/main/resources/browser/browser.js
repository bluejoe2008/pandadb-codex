"use strict";

const form = document.querySelector("#query-form");
const editor = document.querySelector("#query");
const run = document.querySelector("#run");
const status = document.querySelector("#status");
const summary = document.querySelector("#result-summary");
const results = document.querySelector("#results");
const inspector = document.querySelector("#inspector-body");
const previewTabs = document.querySelector("#preview-tabs");
const previews = new Map();
const exampleBinding = document.querySelector("#example-binding");
const exampleParameters = document.querySelector("#example-parameters");
let exampleId = null;
const theme = document.querySelector("#browser-theme");
const themeKey = "pandadb.browser.theme";

try {
  const saved = localStorage.getItem(themeKey);
  if (Array.from(theme.options).some(option => option.value === saved)) theme.value = saved;
} catch {
  // The default also works when browser storage is unavailable.
}
function applyTheme() {
  document.documentElement.dataset.theme = theme.value;
}
applyTheme();
theme.addEventListener("change", () => {
  applyTheme();
  try { localStorage.setItem(themeKey, theme.value); } catch { /* Keep the choice for this page. */ }
});

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function activatePreview(typeName) {
  for (const [name, { tab, panel }] of previews) {
    const selected = name === typeName;
    tab.tabIndex = selected ? 0 : -1;
    tab.setAttribute("aria-selected", String(selected));
    panel.hidden = !selected;
  }
}

function clearPreview(typeName, entry) {
  entry.valueButton?.setAttribute("aria-pressed", "false");
  entry.valueButton = null;
  entry.panel.replaceChildren(element("p", `点击查询结果中的 ${typeName} 值查看详情。`, "quiet"));
}

function previewFor(typeName) {
  if (previews.has(typeName)) return previews.get(typeName);
  const id = `preview-${previews.size}`;
  const tab = element("button", `${typeName} 预览`, "preview-tab");
  tab.id = `${id}-tab`;
  tab.type = "button";
  tab.setAttribute("role", "tab");
  tab.setAttribute("aria-controls", id);
  tab.setAttribute("aria-selected", "false");
  tab.tabIndex = -1;
  tab.addEventListener("click", () => activatePreview(typeName));
  const panel = element("div", undefined, "inspector-body");
  panel.id = id;
  panel.hidden = true;
  panel.tabIndex = 0;
  panel.setAttribute("role", "tabpanel");
  panel.setAttribute("aria-labelledby", tab.id);
  previewTabs.append(tab);
  inspector.append(panel);
  const entry = { tab, panel, valueButton: null };
  clearPreview(typeName, entry);
  previews.set(typeName, entry);
  return entry;
}

previewFor("BLOB");
for (const button of document.querySelectorAll("#built-in-types-title + ul .capability-name, #extended-types-title + ul .capability-name")) {
  previewFor(button.textContent.trim());
}
activatePreview("BLOB");

previewTabs.addEventListener("keydown", event => {
  const entries = [...previews.entries()];
  const index = entries.findIndex(([, { tab }]) => tab === event.target);
  if (index < 0) return;
  const last = entries.length - 1;
  const next = { ArrowRight: (index + 1) % entries.length, ArrowLeft: (index + last) % entries.length, Home: 0, End: last };
  if (!Object.hasOwn(next, event.key)) return;
  event.preventDefault();
  const [name, entry] = entries[next[event.key]];
  activatePreview(name);
  entry.tab.focus();
});

function sizeLabel(size) {
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KiB`;
  return `${(size / (1024 * 1024)).toFixed(1)} MiB`;
}

const formats = {
  img: new Set(["image/png", "image/jpeg", "image/gif", "image/webp", "image/avif", "image/svg+xml"]),
  audio: new Set(["audio/mpeg", "audio/wav", "audio/x-wav", "audio/ogg", "audio/flac", "audio/mp4"]),
  video: new Set(["video/mp4", "video/webm", "video/ogg"]),
  text: new Set(["text/plain", "text/csv", "application/json"])
};

function showBlob(blob, panel) {
  const metadata = element("p", [blob.summary, blob.mimeType, sizeLabel(blob.size)].filter(Boolean).join(" · "), "quiet");
  const preview = element("div");
  const download = element("a", "下载原始文件", "download");
  const url = blob.url.slice(1);
  download.href = url + "?download";
  download.download = "";
  panel.replaceChildren(metadata, preview, download);

  const mediaType = ["img", "audio", "video"].find(tag => formats[tag].has(blob.mimeType));
  if (mediaType) {
    const media = element(mediaType);
    if (mediaType === "img") media.alt = `${blob.typeName || "BLOB"} 原图`;
    else media.controls = true;
    media.addEventListener("error", () => {
      preview.replaceChildren(element("p", "无法预览此文件。请重新运行查询，或下载原始文件。", "quiet"));
    });
    media.src = url;
    preview.append(media);
  } else if (formats.text.has(blob.mimeType)) {
    if (blob.size === 0) {
      preview.append(element("p", "空文件。", "quiet"));
      return;
    }
    fetch(url, { headers: { Range: "bytes=0-8191" } }).then(async response => {
      if (!response.ok) throw new Error();
      const content = await response.text();
      preview.append(element("pre", content));
      if (blob.size > 8192) preview.append(element("p", "预览前 8 KiB。", "quiet"));
    }).catch(() => {
      preview.replaceChildren(element("p", "预览已失效，请重新运行查询。", "quiet"));
    });
  } else {
    preview.append(element("p", "此文件类型可下载查看。", "quiet"));
  }
}

function mediaLink(url) {
  return typeof url === "string" && /^\/api\/blobs\/[0-9a-f-]{36}$/.test(url);
}

function showDna(preview, panel) {
  const bases = typeof preview?.summary === "string" ? preview.summary.replace(/…$/, "") : "";
  const length = preview?.length;
  if (!/^[ACGTN]{1,32}$/.test(bases) || !Number.isSafeInteger(length) || length < bases.length) return false;

  const counts = { A: 0, C: 0, G: 0, T: 0, N: 0 };
  const rows = element("div", undefined, "dna-sequence");
  rows.setAttribute("role", "img");
  rows.setAttribute("aria-label", `碱基序列 ${bases}`);
  for (let start = 0; start < bases.length; start += 12) {
    const row = element("div", undefined, "dna-row");
    row.append(element("span", String(start + 1), "dna-position"));
    for (const base of bases.slice(start, start + 12)) {
      counts[base] += 1;
      row.append(element("span", base, `dna-base dna-${base}`));
    }
    rows.append(row);
  }

  const distribution = element("div", undefined, "dna-distribution");
  const bar = element("div", undefined, "dna-bar");
  bar.setAttribute("aria-hidden", "true");
  const legend = element("ul", undefined, "dna-legend");
  for (const [base, count] of Object.entries(counts)) {
    const entry = element("li");
    entry.append(element("span", base, `dna-base dna-${base}`), element("span", String(count)));
    legend.append(entry);
    if (count > 0) {
      const segment = element("span", undefined, `dna-${base}`);
      segment.style.flexGrow = count;
      bar.append(segment);
    }
  }
  const positions = length > bases.length ? `显示前 ${bases.length} 个` : "完整序列";
  distribution.append(element("h3", "预览碱基分布"), bar, legend);
  panel.append(element("h3", "碱基序列"), element("p", `${length.toLocaleString("zh-CN")} 个碱基 · ${positions}`, "dna-meta"), rows, distribution);
  return true;
}

function showTyped(value, panel) {
  panel.replaceChildren();
  if (value.typeName === "DNA" && showDna(value.preview, panel)) return;
  if (mediaLink(value.graphicUrl)) {
    const figure = element("figure", undefined, "preview-graphic");
    const graphic = element("img");
    graphic.alt = `${value.typeName} 结构图`;
    graphic.addEventListener("error", () => {
      figure.replaceChildren(element("p", "结构图不可用，可查看下方属性。", "quiet"));
    });
    graphic.src = value.graphicUrl.slice(1);
    figure.append(graphic);
    panel.append(figure);
  }
  const entries = Object.entries(value.preview || {});
  if (!entries.length) panel.append(element("p", "此值没有其他预览信息。", "quiet"));
  else panel.append(propertyList(entries, { summary: "摘要", format: "格式", length: "长度" }));
}

function previewButton(typeName, subtitle, show, enabled = true) {
  const { panel } = previewFor(typeName);
  const button = element("button", typeName, "preview-value");
  button.type = "button";
  button.setAttribute("aria-controls", panel.id);
  button.setAttribute("aria-pressed", "false");
  if (subtitle) button.append(element("small", subtitle));
  if (!enabled) {
    button.disabled = true;
    button.title = "此结果仅包含 BLOB 元数据";
  } else button.addEventListener("click", () => {
    const entry = previews.get(typeName);
    if (entry.valueButton !== button) {
      entry.valueButton?.setAttribute("aria-pressed", "false");
      entry.valueButton = button;
      button.setAttribute("aria-pressed", "true");
      show(panel);
    }
    activatePreview(typeName);
    if (window.matchMedia("(max-width: 760px)").matches) previewTabs.scrollIntoView({ block: "nearest" });
  });
  return button;
}

function propertyList(entries, labels = {}) {
  const fields = element("dl");
  for (const [name, value] of entries) {
    const definition = element("dd");
    definition.append(renderValue(value));
    fields.append(element("dt", Object.hasOwn(labels, name) ? labels[name] : name), definition);
  }
  return fields;
}

function expandable(label, properties) {
  const details = element("details");
  details.append(element("summary", label), propertyList(Object.entries(properties)));
  return details;
}

function renderValue(value) {
  if (value === null) return element("span", "null", "scalar");
  if (Array.isArray(value)) {
    const list = element("ol", undefined, "sequence");
    for (const item of value) {
      const entry = element("li");
      entry.append(renderValue(item));
      list.append(entry);
    }
    return list;
  }
  if (typeof value === "object") {
    if (value.kind === "blob" && typeof value.mimeType === "string") {
      const button = previewButton(value.typeName || "BLOB", `${value.mimeType} · ${sizeLabel(value.size)}`,
        panel => showBlob(value, panel), mediaLink(value.url));
      button.classList.add("blob");
      return button;
    }
    if (value.kind === "typed") {
      const synopsis = typeof value.preview?.summary === "string" ? value.preview.summary : "";
      return previewButton(value.typeName, synopsis, panel => showTyped(value, panel));
    }
    if (value.kind === "node" && value.properties) return expandable(`${(value.labels || []).join(":") || "节点"} #${value.id}`, value.properties);
    if (value.kind === "relationship" && value.properties) return expandable(`${value.type} · #${value.from} → #${value.to}`, value.properties);
    return expandable(`{ ${Object.keys(value).length} 项 }`, value);
  }
  return element("span", String(value), typeof value === "string" ? "string" : "scalar");
}

function render(payload) {
  const { columns, rows, elapsedMs, limited, updated } = payload;
  summary.textContent = `${elapsedMs} ms`;
  if (!rows.length) {
    status.textContent = updated ? "写入成功。" : columns.length ? "查询没有返回记录。" : "语句执行完成。";
    return;
  }
  const table = element("table");
  const headers = table.createTHead().insertRow();
  const rowHeading = element("th", "#", "row-number");
  rowHeading.scope = "col";
  headers.append(rowHeading);
  for (const column of columns) {
    const heading = element("th", column);
    heading.scope = "col";
    headers.append(heading);
  }
  const body = table.createTBody();
  for (const [index, row] of rows.entries()) {
    const entry = body.insertRow();
    entry.append(element("td", String(index + 1), "row-number"));
    for (const value of row) entry.insertCell().append(renderValue(value));
  }
  results.replaceChildren(table);
  results.hidden = false;
  if (limited) status.textContent = `显示 ${rows.length} 行，部分结果已截断。`;
  else {
    status.hidden = true;
    summary.textContent = `${rows.length} 行 · ${elapsedMs} ms`;
  }
}

form.addEventListener("submit", async event => {
  event.preventDefault();
  if (run.disabled || !editor.value.trim()) return;
  run.disabled = true;
  run.textContent = "运行中…";
  status.hidden = false;
  status.classList.remove("error");
  status.textContent = "正在执行查询…";
  results.hidden = true;
  results.replaceChildren();
  summary.textContent = "";
  for (const [name, entry] of previews) clearPreview(name, entry);
  try {
    const headers = { "Content-Type": "text/plain; charset=utf-8" };
    if (exampleId !== null) headers["X-PandaDB-Example"] = exampleId;
    const response = await fetch("api/query", {
      method: "POST", headers, body: editor.value
    });
    const payload = await response.json();
    if (!response.ok) throw new Error(payload.error);
    render(payload);
  } catch (error) {
    status.classList.add("error");
    status.textContent = error.message || "查询失败。";
  } finally {
    run.disabled = false;
    run.textContent = "运行查询";
  }
});

editor.addEventListener("keydown", event => {
  if (event.key === "Enter" && (event.ctrlKey || event.metaKey)) {
    event.preventDefault();
    form.requestSubmit();
  }
});

function bindExample(button) {
  exampleId = button?.dataset.example ?? null;
  exampleBinding.hidden = exampleId === null;
  exampleParameters.textContent = exampleId === null ? "" : `已绑定示例参数 ${button.dataset.exampleParameters}`;
}

document.querySelector("#clear-example").addEventListener("click", () => {
  bindExample(null);
  editor.focus();
});

function fillEditor(query, button) {
  bindExample(button);
  editor.value = query;
  editor.focus();
  editor.setSelectionRange(query.length, query.length);
}

let activeUsage = null;
for (const item of document.querySelectorAll(".capability-item")) {
  const trigger = item.querySelector(".capability-name");
  const popup = item.querySelector(".capability-description");
  const body = popup.querySelector(".capability-body");
  const usage = { item, close, place, pinned: false };
  let hoverTimer;
  let closeTimer;

  function place() {
    const { clientWidth, clientHeight } = document.documentElement;
    const anchor = trigger.getBoundingClientRect();
    if (anchor.bottom <= 0 || anchor.top >= clientHeight) {
      close();
      return;
    }
    const margin = 12;
    const gap = 8;
    const above = anchor.top - margin - gap;
    const below = clientHeight - anchor.bottom - margin - gap;
    const height = popup.offsetHeight - body.offsetHeight + body.scrollHeight;
    const openBelow = below >= height || below >= above;
    popup.style.maxHeight = `${Math.max(0, openBelow ? below : above)}px`;
    popup.style.left = `${Math.max(margin, Math.min(anchor.left, clientWidth - margin - popup.offsetWidth))}px`;
    popup.style.top = `${openBelow ? anchor.bottom + gap : anchor.top - gap - popup.offsetHeight}px`;
  }

  function close(restoreFocus = false) {
    clearTimeout(hoverTimer);
    clearTimeout(closeTimer);
    if (popup.hidden) return;
    if (restoreFocus && popup.contains(document.activeElement)) trigger.focus({ preventScroll: true });
    popup.hidden = true;
    trigger.setAttribute("aria-expanded", "false");
    usage.pinned = false;
    if (activeUsage === usage) activeUsage = null;
  }
  function open() {
    clearTimeout(hoverTimer);
    clearTimeout(closeTimer);
    if (!popup.hidden) return;
    activeUsage?.close();
    popup.hidden = false;
    body.scrollTop = 0;
    trigger.setAttribute("aria-expanded", "true");
    activeUsage = usage;
    place();
  }
  item.addEventListener("pointerenter", event => {
    if (event.pointerType === "touch") return;
    clearTimeout(closeTimer);
    if (popup.hidden) {
      hoverTimer = setTimeout(() => {
        if (!activeUsage?.pinned) open();
      }, 100);
    }
  });
  item.addEventListener("pointerleave", event => {
    clearTimeout(hoverTimer);
    if (event.pointerType !== "touch" && !usage.pinned && !item.contains(document.activeElement)) {
      closeTimer = setTimeout(() => close(), 180);
    }
  });
  item.addEventListener("focusin", open);
  item.addEventListener("focusout", event => {
    if (!item.contains(event.relatedTarget) && !item.matches(":hover")) close();
  });
  trigger.addEventListener("click", () => {
    if (usage.pinned) close();
    else {
      open();
      if (activeUsage === usage) usage.pinned = true;
    }
  });
  popup.querySelector(".capability-close").addEventListener("click", () => close(true));
  for (const button of item.querySelectorAll(".use-capability-example")) {
    button.addEventListener("click", () => {
      fillEditor(button.closest(".capability-usage").querySelector(".capability-example").textContent, button);
      close();
    });
  }
}
document.addEventListener("pointerdown", event => {
  if (activeUsage && !activeUsage.item.contains(event.target)) activeUsage.close();
});
document.addEventListener("keydown", event => {
  if (event.key === "Escape" && activeUsage) {
    activeUsage.close(true);
    event.preventDefault();
  }
});
window.addEventListener("resize", () => activeUsage?.place());
window.addEventListener("scroll", () => activeUsage?.place());

if (document.body.dataset.readOnly === "true") {
  document.querySelector("#browser-mode").textContent = "在线演示 · 只读";
  const photo = document.querySelector("#photo-example");
  photo.textContent = "浏览合影";
  photo.dataset.query = "MATCH (e:Event)\nRETURN e.name AS `活动`, e.image AS `合影`\nORDER BY e.name LIMIT 10";
  const quick = document.querySelector("#quick-example");
  quick.textContent = "识别合影中的人物";
  quick.dataset.query = "MATCH (e:Event {name: '参加NDBC2020'})-[:CONTAINS]->(p:Person)-[:WORKS_AT]->(o:Organization)\n" +
    "RETURN p.name AS `人物`, o.name AS `组织`";
  editor.value = photo.dataset.query;
}
for (const example of document.querySelectorAll("[data-query]")) {
  example.addEventListener("click", () => fillEditor(example.dataset.query, example));
}
