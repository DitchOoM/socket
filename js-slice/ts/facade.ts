// The hand-written part: what @JsExport could not say. ~40 lines. Everything here is typed against the GENERATED d.ts.
import * as raw from './generated/socket-js-slice';

export type FailureKind =
  | 'unreachable' | 'untrusted' | 'noCommonProtocol' | 'scopeEnded' | 'deadline'
  | 'peerFinished' | 'peerClosed' | 'peerReset' | 'weFinished' | 'weClosed' | 'weReset'
  | 'lost' | 'broke' | 'other';

export interface Failure { readonly kind: FailureKind; readonly message: string }

/** The discriminated union the generated d.ts cannot give: `kind` is a string there, so `switch` never narrows. */
export type ConnectResult =
  | { readonly kind: 'connected'; readonly connection: Connection }
  | { readonly kind: 'failed'; readonly failure: Failure };

export type ReceiveStep =
  | { readonly kind: 'chunk'; readonly bytes: Uint8Array }
  | { readonly kind: 'finished'; readonly failure: Failure };

export type HttpResult =
  | { readonly kind: 'body'; readonly text: string }
  | { readonly kind: 'failed'; readonly failure: Failure };

export class Connection implements AsyncIterable<Uint8Array> {
  constructor(private readonly inner: raw.Connection) {}

  /** Receive to the end as an async iterator; the loop ends normally on a clean end and throws a SliceError otherwise. Each
   *  chunk is a view valid until the next iteration: copy it to keep it. */
  async *[Symbol.asyncIterator](): AsyncIterator<Uint8Array, void, undefined> {
    for (;;) {
      const step = (await this.next()) as ReceiveStep;
      if (step.kind === 'chunk') yield step.bytes;
      else return;
    }
  }

  next(signal?: AbortSignal): Promise<ReceiveStep> {
    return this.inner.next(signal as unknown as raw.AbortSignalLike) as Promise<unknown> as Promise<ReceiveStep>;
  }

  async send(bytes: Uint8Array, signal?: AbortSignal): Promise<Failure | null> {
    return (await this.inner.send(bytes, signal as unknown as raw.AbortSignalLike)) as Failure | null;
  }

  close(): Promise<void> { return this.inner.close(); }
}

export async function connect(host: string, port: number, opts: { tls?: boolean; signal?: AbortSignal } = {}): Promise<ConnectResult> {
  const r = await raw.connect(new raw.ConnectOptions(host, port, opts.tls ?? false), opts.signal as unknown as raw.AbortSignalLike);
  return r instanceof raw.Connected ? { kind: 'connected', connection: new Connection(r.connection) } : { kind: 'failed', failure: (r as raw.ConnectFailed).failure as Failure };
}

export async function httpGet(host: string, port: number, path: string, opts: { tls?: boolean; signal?: AbortSignal } = {}): Promise<HttpResult> {
  const r = await raw.httpGet(host, port, path, opts.tls ?? false, opts.signal as unknown as raw.AbortSignalLike);
  return r instanceof raw.HttpBody ? { kind: 'body', text: r.text } : { kind: 'failed', failure: (r as raw.HttpFailed).failure as Failure };
}
