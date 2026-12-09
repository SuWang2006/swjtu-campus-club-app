(() => {
  for (const field of document.querySelectorAll(".poster-date-field")) {
    const input = field.querySelector("input");
    const display = field.querySelector(".poster-date-placeholder");
    const placeholder = display.textContent;

    function showSelectedDate() {
      display.textContent = input.value ? input.value.replaceAll("-", "/").replace("T", " ") : placeholder;
      field.toggleAttribute("data-date-filled", Boolean(input.value));
    }

    if (CSS.supports("selector(input::-webkit-calendar-picker-indicator)")) {
      field.setAttribute("data-calendar-display", "");
      input.addEventListener("input", showSelectedDate);
      input.addEventListener("change", showSelectedDate);
      showSelectedDate();
    }
  }

  if (typeof HTMLDialogElement === "undefined" || typeof HTMLDialogElement.prototype.showModal !== "function") return;

  function openManagement(dialog) {
    dialog.showModal();
    dialog.querySelector(".management-dialog-close")?.focus({preventScroll: true});
  }

  const initialDialog = document.querySelector("dialog[data-open-management]");
  if (initialDialog) {
    initialDialog.removeAttribute("open");
    openManagement(initialDialog);
  }

  for (const dialog of document.querySelectorAll("dialog.management-dialog")) {
    dialog.addEventListener("click", (event) => {
      if (event.target.closest(".management-dialog-close")) {
        event.preventDefault();
        dialog.close();
      } else if (event.target === dialog) {
        const bounds = dialog.getBoundingClientRect();
        if (event.clientX < bounds.left || event.clientX > bounds.right ||
            event.clientY < bounds.top || event.clientY > bounds.bottom) dialog.close();
      }
    });

    dialog.addEventListener("close", () => {
      if (!dialog.hasAttribute("data-open-management")) return;
      const url = new URL(location.href);
      url.searchParams.delete("selected");
      url.searchParams.delete("roster");
      history.replaceState(history.state, "", url);
      dialog.removeAttribute("data-open-management");
      document.querySelector(`[data-management-dialog="${CSS.escape(dialog.id)}"]`)?.focus({preventScroll: true});
    });
  }

  document.querySelector(".manage-activity-list")?.addEventListener("click", (event) => {
    if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    const link = event.target.closest("[data-management-dialog]");
    const dialog = link && document.getElementById(link.dataset.managementDialog);
    if (!dialog) return;
    event.preventDefault();
    openManagement(dialog);
  });
})();
