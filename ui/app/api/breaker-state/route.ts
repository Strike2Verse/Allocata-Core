import { forwardData } from '../../../lib/forward';

export async function GET(): Promise<Response> {
  return forwardData('/admin/breaker-state');
}
