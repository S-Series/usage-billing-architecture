import { useEffect, useState, type ReactNode } from "react";
import { ping } from "./api";
import { isWatching, wantServer } from "./watching";

/**
 * 서버가 필요한 화면을 감싼다. 서버가 답하지 않으면 "깨우는 중"을 보여 주고, 답할 때까지 2초마다 다시 묻는다.
 * 쓰지 않을 때 꺼 두는 곳에 올렸을 때를 위한 자리다. 묻는 요청이 서버를 깨운다.
 */
export default function Wake({ children }: { children: ReactNode }) {
  const [awake, setAwake] = useState<boolean | null>(null);
  const [seconds, setSeconds] = useState(0);

  useEffect(() => {
    if (awake) return;
    let stop = false;
    const started = Date.now();
    const ask = async () => {
      // 가려진 탭은 서버를 깨우지 않는다.
      if (!isWatching()) {
        timer = window.setTimeout(ask, 2000);
        return;
      }
      wantServer();
      const ok = await ping();
      if (stop) return;
      if (ok) setAwake(true);
      else {
        setAwake(false);
        setSeconds(Math.round((Date.now() - started) / 1000));
        timer = window.setTimeout(ask, 2000);
      }
    };
    let timer = window.setTimeout(ask, 0);
    return () => {
      stop = true;
      window.clearTimeout(timer);
    };
  }, [awake]);

  if (awake === false) {
    return (
      <main>
        <section className="wake">
          <span className="wake-dot" />
          <h1>서버를 깨우는 중입니다</h1>
          <p>
            쓰지 않을 때는 서버를 꺼 둡니다. 큐와 DB, 서버가 차례로 켜지는 데 보통 30초쯤 걸리고, 켜지면 이 화면이 바로 바뀝니다.
          </p>
          <p className="wake-time">{seconds}초째 기다리는 중</p>
        </section>
      </main>
    );
  }
  // 처음 한 번 묻는 동안은 빈 화면으로 둔다. 깨어 있으면 곧바로 내용이 나온다.
  if (awake === null) return <main />;
  return <>{children}</>;
}
