import App from "./App";
import { DocIndex, DocPage } from "./Docs";
import { Link, useRoute } from "./router";
import { TopicIndex, TopicPage } from "./TopicPages";
import { topics } from "./topics";

/** 주소에 따라 페이지를 고른다. 첫 페이지는 실시간 구조도다. */
export default function Root() {
  const path = useRoute();
  const slug = path.startsWith("/why/") ? path.slice("/why/".length) : null;
  const isHome = path === "/";
  const docParts = path.startsWith("/docs") ? path.split("/").slice(2) : null;
  return (
    <>
      <nav className="site-nav">
        <div className="site-nav-inner">
          <Link to="/" className={isHome ? "active" : undefined}>
            실시간 흐름
          </Link>
          <Link to="/why" className={path === "/why" ? "active" : undefined}>
            왜, 어떻게
          </Link>
          <Link to="/docs" className={docParts ? "active" : undefined}>
            문서
          </Link>
          <span className="nav-sep" />
          {topics.map((t) => (
            <Link key={t.slug} to={`/why/${t.slug}`} className={slug === t.slug ? "active small" : "small"}>
              {t.title}
            </Link>
          ))}
        </div>
      </nav>
      {isHome ? (
        <App />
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
