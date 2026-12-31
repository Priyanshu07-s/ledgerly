import type { SseDonePayload, SseProposalNotification } from '../types';
import { AuthExpiredHandler, parseErrorResponse } from './client';

export interface StreamChatCallbacks {
  onSession: (sessionId: string) => void;
  onDelta: (chunk: string) => void;
  onProposal: (proposal: SseProposalNotification) => void;
  onDone: (done: SseDonePayload) => void;
  onError: (code: string, message: string) => void;
}

/**
 * Streams POST /api/assistant/chat using fetch + ReadableStream because EventSource
 * does not support POST bodies or Authorization bearer headers.
 */
export async function streamAssistantChat(
  token: string,
  message: string,
  sessionId: string | null,
  callbacks: StreamChatCallbacks,
  onAuthExpired?: AuthExpiredHandler,
  signal?: AbortSignal
): Promise<void> {
  const response = await fetch('/api/assistant/chat', {
    method: 'POST',
    headers: {
      'Authorization': `Bearer ${token}`,
      'Content-Type': 'application/json',
      'Accept': 'text/event-stream, application/json',
    },
    body: JSON.stringify(sessionId ? { message, sessionId } : { message }),
    signal,
  });

  if (!response.ok) {
    const error = await parseErrorResponse(response);
    if (error.isExpiredAuth && onAuthExpired) {
      onAuthExpired();
    }
    throw error;
  }

  if (!response.body) {
    throw new Error('Assistant response stream is unavailable.');
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let currentEvent = '';
  let dataLines: string[] = [];

  const dispatchFrame = (): void => {
    if (!currentEvent && dataLines.length === 0) {
      return;
    }
    const eventName = currentEvent || 'message';
    const rawData = dataLines.join('\n');
    currentEvent = '';
    dataLines = [];

    if (!rawData) {
      return;
    }
    try {
      const parsed = JSON.parse(rawData) as Record<string, unknown>;
      switch (eventName) {
        case 'session':
          if (typeof parsed.sessionId === 'string') {
            callbacks.onSession(parsed.sessionId);
          }
          break;
        case 'delta':
          if (typeof parsed.content === 'string') {
            callbacks.onDelta(parsed.content);
          }
          break;
        case 'proposal':
          callbacks.onProposal(parsed as unknown as SseProposalNotification);
          break;
        case 'done':
          callbacks.onDone(parsed as unknown as SseDonePayload);
          break;
        case 'error':
          callbacks.onError(
            typeof parsed.code === 'string' ? parsed.code : 'ASSISTANT_ERROR',
            typeof parsed.message === 'string' ? parsed.message : 'Assistant failed to generate a response'
          );
          break;
        default:
          break;
      }
    } catch {
      // Ignore malformed SSE payload frames safely
    }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    buffer += decoder.decode(value, { stream: true });

    let newlineIndex = buffer.indexOf('\n');
    while (newlineIndex !== -1) {
      const rawLine = buffer.slice(0, newlineIndex).replace(/\r$/, '');
      buffer = buffer.slice(newlineIndex + 1);

      if (rawLine === '') {
        dispatchFrame();
      } else if (rawLine.startsWith('event:')) {
        currentEvent = rawLine.slice('event:'.length).trim();
      } else if (rawLine.startsWith('data:')) {
        dataLines.push(rawLine.slice('data:'.length).trimStart());
      }
      newlineIndex = buffer.indexOf('\n');
    }
  }

  const trailing = buffer.replace(/\r$/, '');
  if (trailing) {
    if (trailing.startsWith('event:')) {
      currentEvent = trailing.slice('event:'.length).trim();
    } else if (trailing.startsWith('data:')) {
      dataLines.push(trailing.slice('data:'.length).trimStart());
    }
  }
  dispatchFrame();
}
