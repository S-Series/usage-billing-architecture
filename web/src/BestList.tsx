import type { Best } from "./best";
import { Link } from "./router";

/**
 * "이게 최선일까?" 질문 목록. 첫눈에는 질문과 한 줄 답만 보이고, 누르면 다른 방법과의 비교가 펼쳐진다.
 */
export default function BestList({ items, open }: { items: Best[]; open?: boolean }) {
  return (
    <div className="best-list">
      {items.map((b) => (
        <details key={b.id} className="best" open={open}>
          <summary>
            <span className="best-q">{b.q}</span>
            <span className="best-a">{b.a}</span>
          </summary>
          <div className="best-body">
            <div className="best-options">
              {b.options.map((o) => (
                <div key={o.name} className={o.chosen ? "best-option chosen" : "best-option"}>
                  <p className="best-name">
                    {o.chosen && <span className="best-pick">고른 방법</span>}
                    {o.name}
                  </p>
                  {o.good && (
                    <p className="best-good">
                      <span aria-hidden="true">＋</span>
                      {o.good}
                    </p>
                  )}
                  {o.lose && (
                    <p className="best-lose">
                      <span aria-hidden="true">－</span>
                      {o.lose}
                    </p>
                  )}
                </div>
              ))}
            </div>
            <dl className="best-facts">
              {b.price && (
                <>
                  <dt>대신 감수한 것</dt>
                  <dd>{b.price}</dd>
                </>
              )}
              {b.switchWhen && (
                <>
                  <dt>조건이 바뀌면</dt>
                  <dd>{b.switchWhen}</dd>
                </>
              )}
              {b.changed && (
                <>
                  <dt>처음 생각에서 바뀐 것</dt>
                  <dd>
                    <span className="best-from">{b.changed.from}</span>
                    <span aria-hidden="true"> → </span>
                    <span className="best-to">{b.changed.to}</span>
                  </dd>
                </>
              )}
            </dl>
            <p className="best-sources">
              문서에서 보기:
              {b.sources.map((s) => (
                <Link key={s.doc + (s.at ?? "")} to={`/docs/${s.doc}${s.at ? `/${encodeURIComponent(s.at)}` : ""}`}>
                  {s.label}
                </Link>
              ))}
            </p>
          </div>
        </details>
      ))}
    </div>
  );
}
