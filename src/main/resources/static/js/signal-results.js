// The signal results page is rendered by the server and works without this script. The script opens the guide, applies a
// filter as soon as it is chosen, and opens a row wherever it is clicked.
(() => {
  const guide = document.getElementById('sr-guide');
  document.querySelector('[data-sr-guide-toggle]')?.addEventListener('click', event => {
    guide.hidden = !guide.hidden;
    event.currentTarget.setAttribute('aria-expanded', String(!guide.hidden));
  });

  const form = document.querySelector('[data-sr-filters]');
  if (form) {
    // Dates wait for the button: a date being typed is already "valid" halfway through its year.
    form.querySelectorAll('select').forEach(select => select.addEventListener('change', () => form.requestSubmit()));
    // Filters left at "all" stay out of the address.
    form.addEventListener('formdata', event => {
      [...event.formData.entries()].forEach(([name, value]) => { if (value === '') event.formData.delete(name); });
    });
  }

  // On phones the filters fold behind this button (see the last rule of signal-results.css).
  document.querySelector('[data-sr-filters-toggle]')?.addEventListener('click', event =>
    event.currentTarget.setAttribute('aria-expanded', String(form.classList.toggle('is-open'))));

  document.querySelectorAll('[data-sr-row]').forEach(row => row.addEventListener('click', event => {
    if (event.target.closest('a, button') || window.getSelection()?.toString()) return;
    const link = row.querySelector('[data-sr-link]');
    if (event.ctrlKey || event.metaKey) window.open(link.href, '_blank', 'noopener');
    else window.location.assign(link.href);
  }));
})();
