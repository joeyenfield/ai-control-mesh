// The console's theme, set before the page draws so it never flashes the other one. A file rather
// than an inline script, so the Content-Security-Policy allows only this server's own scripts.
try {
  const t = localStorage.getItem("ai-proxy-theme") || "system";
  document.documentElement.dataset.theme = t === "system" ? (matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light") : t;
} catch { document.documentElement.dataset.theme = "light"; }
