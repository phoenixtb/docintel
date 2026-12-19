// Applies the saved theme before first paint, so the page does not flash. Dark is the default;
// only an explicit saved 'light' overrides it. A file, not an inline script: the page's
// Content-Security-Policy allows no inline script of the app's own.
if (localStorage.getItem('theme') !== 'light') {
  document.documentElement.classList.add('dark');
}
