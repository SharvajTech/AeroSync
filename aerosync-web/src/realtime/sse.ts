/** One Server-Sent Events message (https://html.spec.whatwg.org/multipage/server-sent-events.html). */
export interface SseMessage {
  /** The `id:` of this message, or null when it had none. */
  id: string | null;
  /** The `event:` name; "message" when absent. */
  event: string;
  data: string;
}

/**
 * Incremental parser for a text/event-stream body: feed it decoded chunks as
 * they arrive (a chunk may end in the middle of a line or message) and it
 * returns the messages completed so far. Comment lines (": keepalive") are
 * ignored.
 */
export class SseParser {
  private buffer = '';
  private id: string | null = null;
  private event = '';
  private data: string[] = [];
  private hasData = false;

  push(chunk: string): SseMessage[] {
    this.buffer += chunk;
    const messages: SseMessage[] = [];
    for (;;) {
      const match = /\r\n|\r|\n/.exec(this.buffer);
      if (!match) break;
      // A lone "\r" at the very end may be the first half of "\r\n": wait for more.
      if (match[0] === '\r' && match.index === this.buffer.length - 1) break;
      const line = this.buffer.slice(0, match.index);
      this.buffer = this.buffer.slice(match.index + match[0].length);
      const message = this.line(line);
      if (message) messages.push(message);
    }
    return messages;
  }

  /** Drops any partial message (the connection closed). */
  reset(): void {
    this.buffer = '';
    this.clear();
  }

  private line(line: string): SseMessage | null {
    if (line === '') {
      if (!this.hasData && !this.event && this.id === null) return null;
      const message: SseMessage = { id: this.id, event: this.event || 'message', data: this.data.join('\n') };
      this.clear();
      return message;
    }
    if (line.startsWith(':')) return null;
    const colon = line.indexOf(':');
    const field = colon === -1 ? line : line.slice(0, colon);
    let value = colon === -1 ? '' : line.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);
    switch (field) {
      case 'data':
        this.data.push(value);
        this.hasData = true;
        break;
      case 'event':
        this.event = value;
        break;
      case 'id':
        if (!value.includes('\u0000')) this.id = value;
        break;
      default:
        // retry and unknown fields are not used
        break;
    }
    return null;
  }

  private clear(): void {
    this.id = null;
    this.event = '';
    this.data = [];
    this.hasData = false;
  }
}
