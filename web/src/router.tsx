import { useEffect, useState, type ReactNode } from "react";
import { tossReturnPath } from "./toss";

/**
 * 주소의 # 뒤를 경로로 쓰는 작은 라우터.
 * 서버 설정 없이 주소마다 페이지를 열 수 있고, 토스 결제창에서 돌아오는 주소(?toss=...)와 겹치지 않는다.
 */
function currentPath(): string {
  const hash = window.location.hash.replace(/^#/, "");
  if (hash !== "") return hash;
  // 토스 결제창에서 돌아온 주소에는 # 뒤가 없다. 결제를 확정하는 운영 화면으로 보낸다.
  return new URLSearchParams(window.location.search).has("toss") ? tossReturnPath() : "/";
}

export function useRoute(): string {
  const [path, setPath] = useState(currentPath);
  useEffect(() => {
    const onChange = () => {
      setPath(currentPath());
      window.scrollTo(0, 0);
    };
    window.addEventListener("hashchange", onChange);
    return () => window.removeEventListener("hashchange", onChange);
  }, []);
  return path;
}

export function Link(props: { to: string; className?: string; children: ReactNode }) {
  return (
    <a href={`#${props.to}`} className={props.className}>
      {props.children}
    </a>
  );
}
