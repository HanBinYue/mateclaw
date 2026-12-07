import type { ObjectDirective } from 'vue'

const cellText = (cell: HTMLTableCellElement) => cell.textContent?.trim() ?? ''
const headerText = (cell: HTMLTableCellElement) => cellText(cell).normalize('NFKC').replace(/[\s\p{P}]/gu, '')

function matchesHeading(copy: HTMLTableCellElement, source: HTMLTableCellElement) {
  const short = headerText(copy)
  const full = headerText(source)
  if (!short || !full) return cellText(copy) === cellText(source)
  if (short === full) return true
  // For Chinese labels the assistant often omits qualifiers between characters.
  if (!/^\p{Script=Han}{2,}/u.test(short) || short.length >= full.length) return false
  let pos = 0
  for (const ch of short) {
    pos = full.indexOf(ch, pos)
    if (pos < 0) return false
    pos++
  }
  return true
}

function repeatsTable(copy: HTMLTableElement, source: HTMLTableElement) {
  const [heading, ...rows] = Array.from(copy.rows)
  const [originalHeading, ...originalRows] = Array.from(source.rows)
  if (!heading || !originalHeading || !rows.length || rows.length !== originalRows.length) return false
  const width = originalHeading.cells.length
  if (width === 1 && rows.length === 1) return false
  const numbered = heading.cells.length === width + 1 && /^(#|序号)$/.test(cellText(heading.cells[0]))
  const offset = numbered ? 1 : 0
  const headings = Array.from(originalHeading.cells)
  if (heading.cells.length !== width + offset
    || !headings.some((cell, i) => headerText(heading.cells[i + offset]) === headerText(cell))
    || !headings.every((cell, i) => matchesHeading(heading.cells[i + offset], cell))) return false
  return rows.every((row, r) => {
    const original = originalRows[r]
    if (row.cells.length !== width + offset || original.cells.length !== width
      || (numbered && cellText(row.cells[0]) !== String(r + 1))) return false
    return Array.from(original.cells).every((cell, i) => {
      const text = cellText(row.cells[i + offset])
      const value = cellText(cell)
      return text === value || (value === '' && ['（空）', '(空)'].includes(text))
    })
  })
}

// Compare the tables that actually made it to the screen. Invalid tool payloads
// render a fallback instead; in that case the Markdown is the only readable table.
const observers = new WeakMap<HTMLElement, MutationObserver>()
const marker = 'data-tool-table-copy'
export const vRepeatedToolTables: ObjectDirective<HTMLElement> = {
  mounted(panel) {
    const bubble = panel.parentElement!
    const sync = () => {
      const sources = Array.from(panel.querySelectorAll<HTMLTableElement>('.tool-result-table > table'))
      for (const table of bubble.querySelectorAll<HTMLTableElement>('[data-quote-answer] > table')) {
        // Preserve links, notes, nested tables and other content absent from raw cells.
        const rich = table.querySelector(':not(thead,tbody,tr,th,td,strong,b,em,i), [colspan], [rowspan]')
        table.toggleAttribute(marker, !rich && sources.some(source => repeatsTable(table, source)))
      }
    }
    sync()
    // A final streaming Markdown render or a recovered tool block can finish after mount.
    const observer = new MutationObserver(sync)
    observer.observe(bubble, { childList: true, characterData: true, subtree: true })
    observers.set(panel, observer)
  },
  beforeUnmount(panel) {
    observers.get(panel)?.disconnect()
    observers.delete(panel)
    panel.parentElement?.querySelectorAll('table[' + marker + ']').forEach(table => table.removeAttribute(marker))
  },
}
