// Node module-resolution hook: map `cloudflare:sockets` to a local stub so
// site/_worker.js and site/functions/*.js import cleanly outside workerd.
const STUB = new URL('./cf-sockets-stub.mjs', import.meta.url).href;

export async function resolve(specifier, context, nextResolve) {
  if (specifier === 'cloudflare:sockets') {
    return { url: STUB, shortCircuit: true };
  }
  return nextResolve(specifier, context);
}
