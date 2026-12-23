// 화면을 실제로 보고 있는지. 탭이 가려져 있거나 한동안 아무 조작이 없으면 서버에 묻는 것을 멈춘다.
// 창만 열어 둔 채 자리를 비워도 서버가 쉴 수 있게 하기 위한 것이다. 마우스나 키를 움직이면 곧바로 다시 묻는다.

const QUIET_MS = 3 * 60 * 1000;
let lastInput = Date.now();

if (typeof window !== "undefined") {
  const touch = () => {
    lastInput = Date.now();
  };
  for (const name of ["pointermove", "pointerdown", "keydown", "wheel", "touchstart", "focus"]) {
    window.addEventListener(name, touch, { passive: true });
  }
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) touch();
  });
}

// 첫 화면은 보기만 해서는 서버를 깨우지 않는다. 운영 화면이나 고객 화면에 들어갔거나 "서버 켜기"를 누른 뒤부터 서버에 묻는다.
const WANTED_KEY = "server-wanted";
export const serverWanted = () => window.sessionStorage.getItem(WANTED_KEY) === "1";
export const wantServer = () => window.sessionStorage.setItem(WANTED_KEY, "1");

export function isWatching(): boolean {
  return !document.hidden && Date.now() - lastInput < QUIET_MS;
}

/** 보고 있을 때만 주기적으로 부른다. */
export function everyWhileWatching(action: () => void, ms: number): () => void {
  const timer = window.setInterval(() => {
    if (isWatching()) action();
  }, ms);
  return () => window.clearInterval(timer);
}
