const GITHUB_OWNER = "Lainy1";
const GITHUB_REPO = "lainy-anime-tracker";
const DEFAULT_VERSION = "v2.1.0";

function parseSemver(tag) {
  const match = String(tag || "").trim().match(/^v?(\d+)\.(\d+)\.(\d+)/i);
  if (!match) return null;
  return [Number(match[1]), Number(match[2]), Number(match[3])];
}

function isVersionAtLeast(candidateTag, minTag) {
  const a = parseSemver(candidateTag);
  const b = parseSemver(minTag);
  if (!a || !b) return true;
  for (let i = 0; i < 3; i += 1) {
    if (a[i] !== b[i]) return a[i] > b[i];
  }
  return true;
}

function detectRepo() {
  const host = window.location.hostname || "";
  const pathParts = (window.location.pathname || "/").split("/").filter(Boolean);

  if (host.endsWith(".github.io")) {
    const owner = host.replace(/\.github\.io$/, "");
    const repo = pathParts.length > 0 ? pathParts[0] : GITHUB_REPO;
    return { owner, repo };
  }
  return { owner: GITHUB_OWNER, repo: GITHUB_REPO };
}

function formatBytes(bytes) {
  if (!Number.isFinite(bytes) || bytes <= 0) return "";
  if (bytes < 1024 * 1024) {
    return `${Math.round(bytes / 1024)} КБ`;
  }
  return `${(bytes / (1024 * 1024)).toFixed(1)} МБ`;
}

async function loadLatestRelease() {
  const { owner, repo } = detectRepo();
  const repoUrl = `https://github.com/${owner}/${repo}`;
  const fallbackReleaseUrl = `${repoUrl}/releases/latest`;

  const navRepo = document.getElementById("nav-repo");
  const mobileNavRepo = document.getElementById("mobile-nav-repo");
  const footerRepo = document.getElementById("footer-repo");
  const footerIssues = document.getElementById("footer-issues");
  const btnWin = document.getElementById("btn-win");
  const btnAndroid = document.getElementById("btn-android");
  const winSize = document.getElementById("win-size");
  const androidSize = document.getElementById("android-size");
  const versionBadge = document.getElementById("version-badge");

  if (navRepo) navRepo.href = repoUrl;
  if (mobileNavRepo) mobileNavRepo.href = repoUrl;
  if (footerRepo) footerRepo.href = repoUrl;
  if (footerIssues) footerIssues.href = `${repoUrl}/issues`;
  if (versionBadge && !versionBadge.textContent.trim()) {
    versionBadge.textContent = `✦ Актуальная версия: ${DEFAULT_VERSION}`;
  }

  if (!btnWin && !btnAndroid && !versionBadge) {
    return;
  }

  try {
    const resp = await fetch(`https://api.github.com/repos/${owner}/${repo}/releases/latest`, {
      headers: { Accept: "application/vnd.github+json" },
    });
    if (!resp.ok) return;

    const release = await resp.json();
    if (!release.tag_name || !isVersionAtLeast(release.tag_name, DEFAULT_VERSION)) {
      return;
    }

    if (versionBadge) {
      versionBadge.textContent = `✦ Актуальная версия: ${release.tag_name}`;
    }

    const releaseUrl = release.html_url || fallbackReleaseUrl;
    if (btnWin) btnWin.href = releaseUrl;
    if (btnAndroid) btnAndroid.href = releaseUrl;

    const assets = Array.isArray(release.assets) ? release.assets : [];
    const exeAsset = assets.find((a) => typeof a.name === "string" && a.name.toLowerCase().endsWith(".exe"));
    const apkAsset = assets.find((a) => typeof a.name === "string" && a.name.toLowerCase().endsWith(".apk"));

    if (exeAsset && btnWin) {
      btnWin.href = exeAsset.browser_download_url;
      const sz = formatBytes(exeAsset.size);
      if (sz && winSize) winSize.textContent = `Windows 10 / 11 • ${sz}`;
    }

    if (apkAsset && btnAndroid) {
      btnAndroid.href = apkAsset.browser_download_url;
      const sz = formatBytes(apkAsset.size);
      if (sz && androidSize) androidSize.textContent = `Android 7.0+ • ${sz}`;
    }
  } catch (_) {
    // Fallback URLs remain active
  }
}

function initMobileMenu() {
  const toggleBtn = document.getElementById("menu-toggle");
  const mobileMenu = document.getElementById("mobile-menu");
  if (!toggleBtn || !mobileMenu) return;

  const setOpen = (open) => {
    toggleBtn.classList.toggle("is-open", open);
    toggleBtn.setAttribute("aria-expanded", open ? "true" : "false");
    toggleBtn.setAttribute("aria-label", open ? "Закрыть меню" : "Открыть меню");
    mobileMenu.classList.toggle("is-open", open);
    mobileMenu.hidden = !open;
  };

  toggleBtn.addEventListener("click", () => {
    const isOpen = toggleBtn.getAttribute("aria-expanded") === "true";
    setOpen(!isOpen);
  });

  mobileMenu.querySelectorAll("a").forEach((link) => {
    link.addEventListener("click", () => setOpen(false));
  });

  document.addEventListener("click", (e) => {
    if (toggleBtn.getAttribute("aria-expanded") !== "true") return;
    const header = toggleBtn.closest(".topbar");
    if (header && !header.contains(e.target)) {
      setOpen(false);
    }
  });

  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && toggleBtn.getAttribute("aria-expanded") === "true") {
      setOpen(false);
    }
  });

  window.addEventListener("resize", () => {
    if (window.innerWidth > 768 && toggleBtn.getAttribute("aria-expanded") === "true") {
      setOpen(false);
    }
  });
}

document.addEventListener("DOMContentLoaded", () => {
  initMobileMenu();
  loadLatestRelease();
});
