export function debouncedSearch(run, delay = 250) {
  let timer;
  let pending;

  function cancel() {
    clearTimeout(timer);
    pending?.abort();
    pending = undefined;
  }

  function request(value, immediate = false) {
    cancel();
    const controller = new AbortController();
    pending = controller;
    if (immediate) run(value, controller.signal);
    else timer = setTimeout(() => run(value, controller.signal), delay);
  }

  return { request, cancel };
}
