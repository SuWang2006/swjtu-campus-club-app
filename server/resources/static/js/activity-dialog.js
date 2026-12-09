(() => {
  const dialog = document.querySelector(".activity-dialog");
  if (!dialog || typeof dialog.showModal !== "function") return;

  const content = dialog.querySelector(".activity-dialog-content");
  const loading = dialog.querySelector(".activity-dialog-loading");
  const error = dialog.querySelector(".activity-dialog-error");
  const actionError = dialog.querySelector("template.activity-dialog-action-error");
  const desktop = window.matchMedia("(min-width: 721px)");
  const detailLabel = dialog.getAttribute("aria-label");
  let current;
  let pressedBackdrop = false;

  function showError(link) {
    const message = error.content.cloneNode(true);
    message.querySelector("[data-activity-full-link]").href = link.href ?? link.form.dataset.notificationTarget;
    content.replaceChildren(message);
  }

  async function renderDetail(activity, response) {
    if (!response.ok) throw new Error("Detail request failed");
    const page = new DOMParser().parseFromString(await response.text(), "text/html");
    const sheet = page.querySelector(activity.isClub ? ".club-detail-sheet" : ".activity-detail-sheet");
    if (!sheet) throw new Error("Details are unavailable");

    const status = sheet.querySelector("template[data-activity-card-status]");
    if (status) activity.card?.querySelector(".luma-card-status")?.replaceChildren(status.content.cloneNode(true));
    const avatar = sheet.querySelector("[data-club-avatar]");
    if (avatar) activity.card?.querySelector("[data-club-avatar]")?.replaceWith(avatar.cloneNode(true));
    if (current !== activity || !dialog.open) return;

    sheet.querySelector("[data-activity-detail-back], [data-club-detail-back]")?.remove();
    content.replaceChildren(sheet);

    const row = activity.link.closest("[data-notification-unread]");
    if (row) {
      row.dataset.notificationUnread = "false";
      const badge = document.querySelector(".noti-btn .nav-badge");
      const updatedBadge = page.querySelector(".noti-btn .nav-badge");
      if (badge && updatedBadge) badge.replaceWith(updatedBadge);
      else if (badge) badge.remove();
    }
  }

  async function openPoster(link, activity) {
    if (activity.posterPending || activity.registrationPending || dialog.dataset.view === "poster") return;
    activity.posterPending = true;
    link.setAttribute("aria-busy", "true");
    try {
      const response = await fetch(link.href, {cache: "no-store"});
      if (!response.ok) throw new Error("Poster request failed");
      const page = new DOMParser().parseFromString(await response.text(), "text/html");
      const poster = page.querySelector(".activity-poster-sheet");
      if (!poster) throw new Error("Poster is unavailable");
      if (current !== activity || !dialog.open) return;

      if (content.contains(link)) {
        activity.detailNodes = Array.from(content.childNodes);
        activity.detailScroll = dialog.scrollTop;
        activity.posterLink = link;
      }
      dialog.dataset.view = "poster";
      dialog.setAttribute("aria-label", dialog.dataset.posterLabel);
      content.replaceChildren(poster);
      dialog.scrollTop = 0;
      dialog.querySelector(".activity-dialog-close button").focus({preventScroll: true});
    } catch {
      if (current === activity && dialog.open) {
        if (content.contains(link)) {
          const message = error.content.cloneNode(true);
          message.querySelector("[data-activity-full-link]").href = link.href;
          content.querySelector("[data-poster-error]")?.remove();
          const notice = document.createElement("div");
          notice.dataset.posterError = "";
          notice.append(message);
          content.prepend(notice);
        } else {
          showError(link);
        }
      }
    } finally {
      activity.posterPending = false;
      link.removeAttribute("aria-busy");
    }
  }

  function isPlainClick(event) {
    return !event.defaultPrevented && event.button === 0 &&
      !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey;
  }

  function detailKind(link) {
    if (!link?.matches("a[href]") || link.hasAttribute("download") ||
        (link.target && link.target !== "_self")) return null;
    const url = new URL(link.href);
    if (url.origin !== window.location.origin) return null;
    if (/^\/activities\/[^/]+\/?$/.test(url.pathname)) return "activity";
    if (/^\/clubs\/[^/]+\/membership\/?$/.test(url.pathname)) return "club";
    return null;
  }

  document.addEventListener("click", async (event) => {
    if (!desktop.matches || !isPlainClick(event)) return;
    const posterLink = event.target.closest("a[data-activity-poster]");
    if (posterLink) {
      event.preventDefault();
      if (!dialog.open) {
        current = {link: posterLink};
        content.replaceChildren(loading.content.cloneNode(true));
        dialog.showModal();
      }
      await openPoster(posterLink, current);
      return;
    }
    const card = event.target.closest("[data-activity-card], [data-club-card]");
    const action = event.target.closest("a, button, input, select, textarea");
    if (dialog.open || (action && !detailKind(action))) return;
    if (!action && (!card || window.getSelection()?.toString())) return;
    const link = card?.querySelector("[data-activity-link], [data-club-link]") ?? action;
    const kind = detailKind(link);
    if (!kind) return;

    event.preventDefault();
    const activity = {card, link, isClub: kind === "club"};
    current = activity;
    if (activity.isClub) {
      dialog.dataset.view = "club";
      dialog.setAttribute("aria-label", dialog.dataset.clubLabel);
    }
    content.replaceChildren(loading.content.cloneNode(true));
    dialog.showModal();
    try {
      await renderDetail(activity, await fetch(activity.link.href, {cache: "no-store"}));
    } catch {
      if (current === activity && dialog.open) showError(activity.link);
    }
  });

  document.addEventListener("submit", async (event) => {
    const form = event.target;
    if (!desktop.matches || dialog.open || !form.matches("form[data-notification-target]")) return;
    const target = new URL(form.dataset.notificationTarget, location.href);
    if (target.origin !== location.origin || !/^\/activities\/[^/]+$/.test(target.pathname)) return;
    event.preventDefault();
    const activity = {link: event.submitter ?? form.querySelector("button"), isClub: false};
    current = activity;
    content.replaceChildren(loading.content.cloneNode(true));
    dialog.showModal();
    try {
      const body = new URLSearchParams(new FormData(form));
      await renderDetail(activity, await fetch(form.action, {method: "POST", body, cache: "no-store"}));
    } catch {
      if (current === activity && dialog.open) showError(activity.link);
    }
  });

  function isBackdrop(event) {
    if (event.target !== dialog) return false;
    const bounds = dialog.getBoundingClientRect();
    return event.clientX < bounds.left || event.clientX > bounds.right ||
      event.clientY < bounds.top || event.clientY > bounds.bottom;
  }

  dialog.addEventListener("pointerdown", (event) => {
    pressedBackdrop = event.button === 0 && isBackdrop(event);
  });

  dialog.addEventListener("click", (event) => {
    if (pressedBackdrop && isBackdrop(event)) dialog.close();
    pressedBackdrop = false;
  });

  dialog.addEventListener("close", () => {
    if (dialog.open) return;
    pressedBackdrop = false;
    current?.link.focus({preventScroll: true});
    current = null;
    delete dialog.dataset.view;
    dialog.setAttribute("aria-label", detailLabel);
    content.replaceChildren();
  });

  dialog.addEventListener("submit", async (event) => {
    const form = event.target;
    const activity = current;
    if (form.matches(".activity-dialog-close") && dialog.dataset.view === "poster" && activity?.detailNodes) {
      event.preventDefault();
      delete dialog.dataset.view;
      dialog.setAttribute("aria-label", detailLabel);
      content.replaceChildren(...activity.detailNodes);
      dialog.scrollTop = activity.detailScroll;
      activity.posterLink.focus({preventScroll: true});
      delete activity.detailNodes;
      return;
    }
    if (!activity || !form.matches("[data-activity-registration], .club-detail-sheet form")) return;
    event.preventDefault();
    if (activity.registrationPending || activity.posterPending) return;

    activity.registrationPending = true;
    try {
      const endpoint = new URL(form.getAttribute("action"), window.location.href);
      const body = new URLSearchParams(new FormData(form));
      if (!activity.isClub) body.set("presentation", "activity-dialog");
      if (event.submitter) {
        if (event.submitter.name) body.append(event.submitter.name, event.submitter.value);
        event.submitter.disabled = true;
      }
      const response = await fetch(endpoint, {method: "POST", body, cache: "no-store"});
      await renderDetail(activity, response);
      if (current === activity && dialog.open) {
        if (activity.isClub && body.get("action") === "follow") {
          const followed = content.querySelector(".club-following-button:hover");
          if (followed) {
            followed.classList.add("just-followed");
            followed.addEventListener("pointerleave", () => followed.classList.remove("just-followed"), {once: true});
          }
        }
        dialog.querySelector(".activity-dialog-close button").focus({preventScroll: true});
      }
    } catch {
      if (current === activity && dialog.open) {
        content.querySelector(".activity-dialog-action-error")?.remove();
        content.prepend(actionError.content.cloneNode(true));
      }
    } finally {
      if (event.submitter?.isConnected) event.submitter.disabled = false;
      activity.registrationPending = false;
    }
  });
})();
