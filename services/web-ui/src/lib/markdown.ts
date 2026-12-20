/**
 * Renders an answer's Markdown as HTML that is safe to insert into the page.
 *
 * An answer is untrusted: the model writes it from the tenant's documents, and a document can
 * tell the model to emit markup. So the HTML `marked` produces is reduced to a fixed list of
 * text-formatting elements, the only attributes kept are a link's `href` (https or mailto) and
 * `title`, and the citation badges are built here from the sanitised DOM, never taken from the
 * answer. The page's Content-Security-Policy is the second layer (csp.mjs).
 *
 * A link is the one thing left that can carry data out, by a click: the policy does not govern
 * navigation. So a link shows where it goes whatever its text says, and a mailto link keeps
 * the address only (no prefilled subject or body).
 */
import DOMPurify from 'dompurify';
import { marked } from 'marked';

const ALLOWED_TAGS = [
  'p', 'ul', 'ol', 'li', 'strong', 'em', 'code', 'pre', 'blockquote', 'h1', 'h2', 'h3', 'h4',
  'h5', 'h6', 'br', 'a', 'table', 'thead', 'tbody', 'tr', 'th', 'td', 'hr', 'sup',
];
const ALLOWED_ATTR = ['href'];
/** Absolute https and mailto only: no script or data URIs, and no link into the app itself. */
const ALLOWED_URI = /^(?:https:\/\/|mailto:)/i;

const CITATION = /\[(\d{1,3})\]/g;
/** Text in these is shown as written: `[1]` in code is an index, not a citation. */
const NO_CITATIONS_IN = 'code, pre, a';

/** Replaces each `[N]` in running text with the badge that opens source N, if there is one. */
function addCitationBadges(root: DocumentFragment, sources: ReadonlySet<number>): void {
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  const texts: Text[] = [];
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    const text = node as Text;
    if (!text.parentElement?.closest(NO_CITATIONS_IN)) texts.push(text);
  }
  for (const text of texts) {
    const value = text.data;
    const parts: (string | Node)[] = [];
    let last = 0;
    for (const match of value.matchAll(CITATION)) {
      if (!sources.has(Number(match[1]))) continue;
      const badge = document.createElement('sup');
      badge.className = 'inline-ref';
      badge.dataset.ref = match[1];
      badge.textContent = match[1];
      parts.push(value.slice(last, match.index), badge);
      last = match.index + match[0].length;
    }
    if (parts.length === 0) continue;
    parts.push(value.slice(last));
    text.replaceWith(...parts);
  }
}

/** Where a link leads and how that is shown; null when it is not a link the app lets through. */
function destination(href: string | null): { href: string; label: string } | null {
  if (!href || !ALLOWED_URI.test(href)) return null;
  let url: URL;
  try {
    url = new URL(href);
  } catch {
    return null;
  }
  if (url.protocol === 'mailto:') {
    const address = url.pathname;
    return /^[^\s@?&]+@[^\s@?&]+$/.test(address) ? { href: `mailto:${address}`, label: address } : null;
  }
  if (url.protocol !== 'https:' || url.username || url.password) return null;
  return { href: url.href, label: url.host };
}

/** `sources`: the numbers of the sources shown with the answer. */
export function renderMarkdown(text: string, sources: ReadonlySet<number>): string {
  const html = marked.parse(text, { breaks: true, gfm: true, async: false });
  const fragment = DOMPurify.sanitize(html, {
    ALLOWED_TAGS,
    ALLOWED_ATTR,
    ALLOWED_URI_REGEXP: ALLOWED_URI,
    ALLOW_DATA_ATTR: false,
    ALLOW_ARIA_ATTR: false,
    RETURN_DOM_FRAGMENT: true,
  });
  // No fragment means the sanitiser could not run here: show nothing, never the raw HTML.
  if (!fragment) return '';
  for (const link of fragment.querySelectorAll('a')) {
    const target = destination(link.getAttribute('href'));
    if (!target) {
      // Its target was refused or is empty: what is left is text, not something clickable.
      link.replaceWith(...link.childNodes);
      continue;
    }
    link.setAttribute('href', target.href);
    link.removeAttribute('title');
    // The answer chooses the link text; the reader is shown the destination regardless.
    if (link.textContent?.trim() !== target.label) link.append(` (${target.label})`);
    // A link leaves the app: a new tab that cannot reach back into this one.
    link.setAttribute('target', '_blank');
    link.setAttribute('rel', 'noopener noreferrer nofollow');
  }
  addCitationBadges(fragment, sources);
  const holder = document.createElement('div');
  holder.append(fragment);
  return holder.innerHTML;
}
