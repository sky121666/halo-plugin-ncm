// @vitest-environment jsdom
import { afterEach, describe, expect, it } from 'vitest'
import { bindPositionDrag } from '../../../frontstage/mini-player/placement'

function pointer(
  type: string,
  init: {
    id?: number
    primary?: boolean
    button?: number
    x?: number
    y?: number
  } = {},
) {
  const event = new Event(type, { bubbles: true, cancelable: true })
  Object.assign(event, {
    pointerId: init.id ?? 1,
    isPrimary: init.primary ?? true,
    button: init.button ?? 0,
    clientX: init.x ?? 0,
    clientY: init.y ?? 0,
  })
  return event
}

function target() {
  const el = document.createElement('div')
  let captured = false
  Object.assign(el, {
    setPointerCapture: () => {
      captured = true
    },
    hasPointerCapture: () => captured,
    releasePointerCapture: () => {
      captured = false
    },
  })
  document.body.append(el)
  return el
}

afterEach(() => {
  document.body.replaceChildren()
})

function clickOnly(el: HTMLElement) {
  const click = new MouseEvent('click', { bubbles: true, cancelable: true, detail: 1 })
  el.dispatchEvent(click)
  return click
}

describe('mini-player touch drag', () => {
  it('accepts a new tap when the post-drag click landed outside the disc', () => {
    const el = target()
    bindPositionDrag(
      el,
      { origin: () => ({ x: 0, y: 0 }), move: () => {}, finish: () => {} },
      new AbortController().signal,
    )
    el.dispatchEvent(pointer('pointerdown'))
    el.dispatchEvent(pointer('pointermove', { x: 400 }))
    el.dispatchEvent(pointer('pointerup', { x: 400 }))
    clickOnly(document.body)
    el.dispatchEvent(pointer('pointerdown', { id: 2 }))
    el.dispatchEvent(pointer('pointerup', { id: 2 }))
    expect(clickOnly(el).defaultPrevented).toBe(false)
  })

  it('does not swallow the next standalone click after a touch drag is cancelled', () => {
    const el = target()
    const signal = new AbortController()
    const callbacks = { origin: () => ({ x: 0, y: 0 }), move: () => {}, finish: () => {} }
    bindPositionDrag(el, callbacks, signal.signal)
    let clicks = 0
    el.addEventListener('click', () => {
      clicks++
    })

    // A touch drag begins and crosses the movement threshold.
    el.dispatchEvent(pointer('pointerdown', { x: 10, y: 10 }))
    el.dispatchEvent(pointer('pointermove', { x: 40, y: 40 }))
    // The browser interrupts the gesture (e.g. touch-scroll takeover): no click follows.
    el.dispatchEvent(pointer('pointercancel'))

    // The next standalone click must still register as a click.
    const next = clickOnly(el)
    expect(next.defaultPrevented).toBe(false)
    expect(clicks).toBe(1)
  })

  it('still swallows the click that naturally follows a completed drag', () => {
    const el = target()
    const signal = new AbortController()
    const callbacks = { origin: () => ({ x: 0, y: 0 }), move: () => {}, finish: () => {} }
    bindPositionDrag(el, callbacks, signal.signal)
    let clicks = 0
    el.addEventListener('click', () => {
      clicks++
    })

    el.dispatchEvent(pointer('pointerdown', { x: 10, y: 10 }))
    el.dispatchEvent(pointer('pointermove', { x: 40, y: 40 }))
    el.dispatchEvent(pointer('pointerup', { x: 40, y: 40 }))

    const afterDrag = clickOnly(el)
    expect(afterDrag.defaultPrevented).toBe(true)
    expect(clicks).toBe(0)
  })

  it('does not swallow the next standalone click after a keyboard click follows a drag', () => {
    const el = target()
    const signal = new AbortController()
    const callbacks = { origin: () => ({ x: 0, y: 0 }), move: () => {}, finish: () => {} }
    bindPositionDrag(el, callbacks, signal.signal)
    let clicks = 0
    el.addEventListener('click', () => {
      clicks++
    })

    el.dispatchEvent(pointer('pointerdown', { x: 10, y: 10 }))
    el.dispatchEvent(pointer('pointermove', { x: 40, y: 40 }))
    el.dispatchEvent(pointer('pointerup', { x: 40, y: 40 }))

    // Keyboard activation on the disc button carries detail 0. It must be allowed
    // through and must also clear the stale flag, otherwise the next standalone click
    // is silently ignored.
    const keyboard = new MouseEvent('click', { bubbles: true, cancelable: true, detail: 0 })
    el.dispatchEvent(keyboard)
    expect(keyboard.defaultPrevented).toBe(false)
    expect(clicks).toBe(1)
    const next = clickOnly(el)
    expect(next.defaultPrevented).toBe(false)
    expect(clicks).toBe(2)
  })
})
