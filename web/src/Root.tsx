import App from "./App";
import Landing from "./Landing";
import { CONTACT_HREF } from "./contact";
import { PortalIndex, PortalPage } from "./Portal";
import { DocIndex, DocPage } from "./Docs";
import { useEffect, useState } from "react";
import { Link, useRoute } from "./router";
import Wake from "./Wake";
import { TopicIndex, TopicPage } from "./TopicPages";
import { topics } from "./topics";

/** 주소에 따라 페이지를 고른다. 첫 페이지는 소개 화면이고, 실시간 구조도와 시연 조작은 /live 다. */
export default function Root() {
  const path = useRoute();
  const slug = path.startsWith("/why/") ? path.slice("/why/".length) : null;
  const isHome = path === "/";
  const isLive = path === "/live";
  const portalParts = path.startsWith("/portal") ? path.split("/").slice(2) : null;
  // 첫 화면에서는 메뉴가 첫 구역 위에 투명하게 얹히고, 내려가면 흰 바탕이 된다.
  const [scrolled, setScrolled] = useState(false);
  useEffect(() => {
    const onScroll = () => setScrolled(window.scrollY > 40);
    onScroll();
    window.addEventListener("scroll", onScroll, { passive: true });
    return () => window.removeEventListener("scroll", onScroll);
  }, []);
  // 운영 화면과 단계별 설명은 한 묶음이라, 메뉴 바로 아래 둘째 줄로 오간다.
  const isPortalPage = !!portalParts?.[0];
  const hasSub = isLive || path === "/why" || slug !== null;
  const docParts = path.startsWith("/docs") ? path.split("/").slice(2) : null;
  return (
    <>
      <nav className={isHome ? (scrolled ? "site-nav home" : "site-nav home clear") : isLive || isPortalPage ? "site-nav wide" : "site-nav"}>
        <div className="site-nav-inner">
          <Link to="/" className="brand">
            사용량 과금 흐름
          </Link>
          <Link to="/" className={isHome ? "active" : undefined}>
            소개
          </Link>
          <Link to="/live" className={isLive || slug !== null ? "active" : undefined}>
            운영 화면
          </Link>
          <Link to="/portal" className={portalParts ? "active" : undefined}>
            고객 화면
          </Link>
          <Link to="/why" className={path === "/why" ? "active" : undefined}>
            왜, 어떻게
          </Link>
          <Link to="/docs" className={docParts ? "active" : undefined}>
            문서
          </Link>
          {(
            <span className="nav-cta">
              {CONTACT_HREF ? (
                <a className="nav-contact" href={CONTACT_HREF} target="_blank" rel="noopener noreferrer">
                  Contact
                </a>
              ) : (
                <span className="nav-contact off" title="연락처 준비 중" aria-disabled="true">
                  Contact
                </span>
              )}
              <Link to="/live" className="nav-demo">
                라이브 데모
              </Link>
            </span>
          )}
        </div>
        {hasSub && (
          <div className="sub-nav">
            <div className="sub-nav-inner">
              <Link to="/live" className={isLive ? "active" : undefined}>
                실시간 흐름
              </Link>
              <span className="sub-nav-label">왜 그렇게 했는지</span>
              {topics.map((t) => (
                <Link key={t.slug} to={`/why/${t.slug}`} className={slug === t.slug ? "active" : undefined}>
                  {t.title}
                </Link>
              ))}
            </div>
          </div>
        )}
      </nav>
      {isHome ? (
        <Landing />
      ) : isLive ? (
        <Wake>
          <App />
        </Wake>
      ) : portalParts ? (
        <Wake>
          <main className={isPortalPage ? "portal-wide" : undefined}>
            {portalParts[0] ? <PortalPage tenantId={decodeURIComponent(portalParts[0])} /> : <PortalIndex />}
          </main>
        </Wake>
      ) : (
        <main>
          {docParts ? (
            docParts[0] ? (
              <DocPage name={docParts[0]} at={docParts[1] ? decodeURIComponent(docParts[1]) : undefined} />
            ) : (
              <DocIndex />
            )
          ) : slug ? (
            <TopicPage slug={slug} />
          ) : (
            <TopicIndex />
          )}
        </main>
      )}
    </>
  );
}
