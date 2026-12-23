import App from "./App";
import { Link, useRoute } from "./router";
import { TopicIndex, TopicPage } from "./TopicPages";
import { topics } from "./topics";

/** 주소에 따라 페이지를 고른다. 첫 페이지는 실시간 구조도다. */
export default function Root() {
  const path = useRoute();
  const slug = path.startsWith("/why/") ? path.slice("/why/".length) : null;
  const isHome = path === "/";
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
        <main>{slug ? <TopicPage slug={slug} /> : <TopicIndex />}</main>
      )}
    </>
  );
}
