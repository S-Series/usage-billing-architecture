import BestList from "./BestList";
import { bestByTopic } from "./best";
import Motion from "./Motion";
import {
  AggregationPicture,
  ClosePicture,
  DedupePicture,
  FailoverPicture,
  IntakePicture,
  ReversalPicture,
  TossPicture,
} from "./Pictures";
import ReconcileMotion from "./ReconcileMotion";
import { Link } from "./router";
import { scenes } from "./scenes";
import { findTopic, topics, type Topic } from "./topics";

/** 주제 목록. */
export function TopicIndex() {
  return (
    <>
      <header>
        <h1>왜, 어떻게 처리했는가</h1>
        <p className="sub">
          처리 주제마다 풀어야 했던 문제, 정한 것과 그 이유, 처리 순서, 확인한 방법, 아직 안 된 것을 적었습니다. 결정 번호(C-번호)는
          docs/04-decisions.md의 번호입니다.
        </p>
      </header>
      <section className="topic-list">
        {topics.map((t, i) => (
          <Link key={t.slug} to={`/why/${t.slug}`} className="topic-card">
            <span className="topic-no">{i + 1}</span>
            <span className="topic-card-body">
              <strong>{t.title}</strong>
              <span className="muted">{t.lead}</span>
              <span className="stage-tag">구조도의 {t.stage}</span>
            </span>
          </Link>
        ))}
      </section>
    </>
  );
}

/** 주제 한 편. */
export function TopicPage({ slug }: { slug: string }) {
  const topic = findTopic(slug);
  if (!topic) {
    return (
      <section className="card">
        <h2>그런 주제가 없습니다</h2>
        <p className="muted">
          <Link to="/why">주제 목록</Link>에서 골라 주세요.
        </p>
      </section>
    );
  }
  const index = topics.indexOf(topic);
  const prev = topics[index - 1];
  const next = topics[index + 1];
  return (
    <article className="topic">
      <header>
        <p className="stage-tag">구조도의 {topic.stage}</p>
        <h1>{topic.title}</h1>
        <p className="lead">{topic.lead}</p>
      </header>

      <section className="card">
        <h2>풀어야 했던 문제</h2>
        <ul className="plain">
          {topic.problem.map((p) => (
            <li key={p}>{p}</li>
          ))}
        </ul>
      </section>

      <section className="card">
        <h2>왜: 정한 것과 그 이유</h2>
        <div className="decisions">
          {topic.decisions.map((d) => (
            <div key={d.what} className="decision">
              <p className="what">
                {d.what}
                {d.ref && <span className="ref">{d.ref}</span>}
              </p>
              <p className="why">{d.why}</p>
            </div>
          ))}
        </div>
      </section>

      <section className="card">
        <h2>어떻게: 느리게 보기</h2>
        {topic.slug === "reconcile" ? (
          <ReconcileMotion />
        ) : topic.slug === "dedupe" ? (
          <DedupePicture />
        ) : topic.slug === "failover" ? (
          <FailoverPicture />
        ) : topic.slug === "reversal" ? (
          <ReversalPicture />
        ) : topic.slug === "intake" ? (
          <IntakePicture />
        ) : topic.slug === "aggregation" ? (
          <AggregationPicture />
        ) : topic.slug === "close" ? (
          <ClosePicture />
        ) : topic.slug === "toss" ? (
          <TossPicture />
        ) : (
          scenes[topic.slug] && <Motion key={topic.slug} scene={scenes[topic.slug]} />
        )}
      </section>

      {bestByTopic[topic.slug] && (
        <section className="card">
          <h2>이게 최선일까?</h2>
          <p className="muted best-intro">다른 방법과 견준 것입니다. 질문을 누르면 펼쳐집니다.</p>
          <BestList items={bestByTopic[topic.slug]} open={bestByTopic[topic.slug].length === 1} />
        </section>
      )}

      <section className="card">
        <h2>처리 순서와 코드</h2>
        <Steps topic={topic} />
        {topic.code && (
          <figure className="code">
            <figcaption>
              {topic.code.caption} <span className="muted">({topic.code.file})</span>
            </figcaption>
            <pre>
              <code>{topic.code.text}</code>
            </pre>
          </figure>
        )}
      </section>

      <section className="card">
        <h2>확인한 방법</h2>
        <ul className="plain">
          {topic.verified.map((v) => (
            <li key={v}>{v}</li>
          ))}
        </ul>
      </section>

      <section className="pending">
        <h2>아직 안 된 것과 한계</h2>
        <ul>
          {topic.limits.map((l) => (
            <li key={l}>{l}</li>
          ))}
        </ul>
      </section>

      <nav className="pager">
        {prev ? <Link to={`/why/${prev.slug}`}>↑ 앞: {prev.title}</Link> : <span />}
        {next ? <Link to={`/why/${next.slug}`}>↓ 다음: {next.title}</Link> : <span />}
      </nav>
    </article>
  );
}

/** 처리 순서를 위에서 아래로 그린다. */
function Steps({ topic }: { topic: Topic }) {
  return (
    <ol className="steps">
      {topic.steps.map((s, i) => (
        <li key={s.title}>
          <div className="step">
            <span className="step-no">{i + 1}</span>
            <div>
              <p className="step-title">{s.title}</p>
              <p className="step-detail">{s.detail}</p>
            </div>
          </div>
          {i < topic.steps.length - 1 && <div className="step-arrow">↓</div>}
        </li>
      ))}
    </ol>
  );
}
