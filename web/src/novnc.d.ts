declare module '@novnc/novnc' {
  export default class RFB extends EventTarget {
    constructor(target: HTMLElement, socket: WebSocket, options: { shared: boolean })
    viewOnly: boolean
    scaleViewport: boolean
    resizeSession: boolean
    disconnect(): void
    focus(): void
  }
}
