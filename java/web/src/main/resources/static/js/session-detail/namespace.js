  function qs(root, sel) { return (root || document).querySelector(sel); }
  function qsa(root, sel) { return Array.prototype.slice.call((root || document).querySelectorAll(sel)); }
  function closest(target, sel) { return target && target.closest ? target.closest(sel) : null; }
  function cssEscape(value) {
    if (window.CSS && typeof CSS.escape === "function") return CSS.escape(value);
    return String(value || "").replace(/["\\]/g, "\\$&");
  }

  function missingToolOutputLabel(presence, fallback) {
    if (presence === 'explicit_null') return '源记录的 output 为 null';
    if (presence === 'omitted') return '源记录未提供 output 字段';
    return fallback;
  }

