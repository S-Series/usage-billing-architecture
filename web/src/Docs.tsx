import { useEffect, useState, type ReactNode } from "react";
import { Link } from "./router";

/**
 * 저장소의 문서를 화면에서 그대로 읽는다. 사본을 두지 않고 README.md와 docs/의 파일을 직접 가져온다.
 */
const raw = {
  ...import.meta.glob("../../README.md", { eager: true, query: "?raw", import: "default" }),
  ...import.meta.glob("../../docs/*.md", { eager: true, query: "?raw", import: "default" }),
} as Record<string, string>;
const images = import.meta.glob("../../docs/images/*", { eager: true, query: "?url", import: "default" }) as Record<
  string,
  string
>;

const nameOf = (path: string) => path.split("/").pop()!.replace(/\.md$/, "");
const docs = new Map(Object.entries(raw).map(([path, text]) => [nameOf(path), text.replace(/\r\n/g, "\n")]));

const ORDER = [
  "README",
  "01-ingestion",
  "02-aggregation-billing",
  "03-data-model",
  "04-decisions",
  "05-scenario-data",
  "06-schema",
  "07-deploy",
  "Concepts",
  "Qurious_01",
  "Qurious_02",
  "Qurious_03",
  "Qurious_04",
];
const names = [...docs.keys()].sort((a, b) => {
  const ia = ORDER.indexOf(a);
  const ib = ORDER.indexOf(b);
  return (ia < 0 ? 99 : ia) - (ib < 0 ? 99 : ib) || a.localeCompare(b);
});
const titleOf = (name: string) => (docs.get(name)!.match(/^#\s+(.+)$/m)?.[1] ?? name).replace(/\*\*/g, "");

export function DocIndex() {
  return (
    <>
      <header>
        <h1>문서</h1>
        <p className="sub">저장소의 README.md와 docs/ 아래 파일을 그대로 보여 줍니다.</p>
      </header>
      <section className="topic-list">
        {names.map((n) => (
          <Link key={n} to={`/docs/${n}`} className="topic-card">
            <span className="topic-card-body">
              <strong>{titleOf(n)}</strong>
              <span className="muted">{n === "README" ? "README.md" : `docs/${n}.md`}</span>
            </span>
          </Link>
        ))}
      </section>
    </>
  );
}

export function DocPage({ name, at }: { name: string; at?: string }) {
  const text = docs.get(name);
  useEffect(() => {
    if (!at) return;
    // 찾아갈 제목이 있으면 그 자리로 내려간다.
    const heading = [...document.querySelectorAll(".doc h1, .doc h2, .doc h3, .doc h4, .doc p")].find((h) =>
      (h.textContent ?? "").includes(at),
    );
    if (heading) {
      heading.scrollIntoView({ block: "start" });
      window.scrollBy(0, -90);
      heading.classList.add("doc-target");
    }
  }, [name, at]);
  if (text === undefined) {
    return (
      <section className="card">
        <h2>그런 문서가 없습니다</h2>
        <p className="muted">
          <Link to="/docs">문서 목록</Link>에서 골라 주세요.
        </p>
      </section>
    );
  }
  return (
    <article className="doc card">
      <p className="doc-path">
        <Link to="/docs">문서</Link> / {name === "README" ? "README.md" : `docs/${name}.md`}
      </p>
      {renderBlocks(text, name)}
    </article>
  );
}

/** 문서의 Mermaid 도식. 라이브러리는 문서를 열 때만 불러온다. */
function Mermaid({ id, source }: { id: string; source: string }) {
  const [svg, setSvg] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    let alive = true;
    import("mermaid")
      .then(async ({ default: mermaid }) => {
        mermaid.initialize({ startOnLoad: false, theme: "neutral", securityLevel: "strict" });
        const result = await mermaid.render(id, source);
        if (alive) setSvg(result.svg);
      })
      .catch(() => alive && setFailed(true));
    return () => {
      alive = false;
    };
  }, [id, source]);
  if (svg) return <div className="doc-diagram" dangerouslySetInnerHTML={{ __html: svg }} />;
  return failed ? <pre>{source}</pre> : <p className="muted">도식을 그리는 중입니다.</p>;
}

// ---------------------------------------------------------------- 마크다운을 화면으로

/** 문서 사이의 링크와 그림 주소를 화면의 주소로 바꾼다. */
function resolve(href: string): { to?: string; href?: string } {
  if (/^https?:/.test(href)) return { href };
  const file = href.split("#")[0].split("/").pop() ?? "";
  if (file.endsWith(".md") && docs.has(file.replace(/\.md$/, ""))) return { to: `/docs/${file.replace(/\.md$/, "")}` };
  return {};
}

function imageUrl(src: string): string | undefined {
  const file = src.split("/").pop();
  const key = Object.keys(images).find((k) => k.split("/").pop() === file);
  return key ? images[key] : undefined;
}

function inline(text: string, keyBase: string): ReactNode[] {
  const out: ReactNode[] = [];
  const pattern = /(`[^`]+`)|(\*\*[^*]+\*\*)|(!?\[[^\]]*\]\([^)]+\))/g;
  let last = 0;
  let m: RegExpExecArray | null;
  let i = 0;
  while ((m = pattern.exec(text))) {
    if (m.index > last) out.push(text.slice(last, m.index));
    const token = m[0];
    const key = `${keyBase}-${i++}`;
    if (token.startsWith("`")) out.push(<code key={key}>{token.slice(1, -1)}</code>);
    else if (token.startsWith("**")) out.push(<strong key={key}>{inline(token.slice(2, -2), key)}</strong>);
    else {
      const [, label, href] = token.match(/^!?\[([^\]]*)\]\(([^)]+)\)$/)!;
      if (token.startsWith("!")) {
        const url = imageUrl(href);
        out.push(url ? <img key={key} src={url} alt={label} /> : <em key={key}>{label}</em>);
      } else {
        const target = resolve(href);
        if (target.to) out.push(<Link key={key} to={target.to}>{label}</Link>);
        else if (target.href) out.push(<a key={key} href={target.href} target="_blank" rel="noreferrer">{label}</a>);
        else out.push(label);
      }
    }
    last = m.index + token.length;
  }
  if (last < text.length) out.push(text.slice(last));
  return out;
}

type Item = { indent: number; ordered: boolean; text: string };

function renderList(items: Item[], key: string): ReactNode {
  // 들여쓰기 깊이에 따라 목록을 겹쳐 그린다.
  const build = (start: number, indent: number): [ReactNode, number] => {
    const children: ReactNode[] = [];
    let i = start;
    const ordered = items[start].ordered;
    while (i < items.length && items[i].indent >= indent) {
      if (items[i].indent > indent) {
        const [nested, next] = build(i, items[i].indent);
        children.push(<li key={`${key}-${i}n`} className="nested">{nested}</li>);
        i = next;
        continue;
      }
      children.push(<li key={`${key}-${i}`}>{inline(items[i].text, `${key}-${i}`)}</li>);
      i++;
    }
    return [ordered ? <ol key={`${key}-${start}l`}>{children}</ol> : <ul key={`${key}-${start}l`}>{children}</ul>, i];
  };
  return build(0, items[0].indent)[0];
}

function renderBlocks(text: string, name: string): ReactNode[] {
  const lines = text.split("\n");
  const out: ReactNode[] = [];
  let i = 0;
  const key = () => `${name}-${out.length}`;
  while (i < lines.length) {
    const line = lines[i];
    if (line.trim() === "") {
      i++;
      continue;
    }
    const fence = line.match(/^\s*```(\w*)/);
    if (fence) {
      const body: string[] = [];
      i++;
      while (i < lines.length && !/^\s*```/.test(lines[i])) body.push(lines[i++]);
      i++;
      out.push(
        fence[1] === "mermaid" ? (
          <Mermaid key={key()} id={`mm-${name.replace(/\W/g, "")}-${out.length}`} source={body.join("\n")} />
        ) : (
          <pre key={key()}>{body.join("\n")}</pre>
        ),
      );
      continue;
    }
    const heading = line.match(/^(#{1,4})\s+(.+)$/);
    if (heading) {
      const level = heading[1].length;
      const content = inline(heading[2], key());
      out.push(
        level === 1 ? <h1 key={key()}>{content}</h1> : level === 2 ? <h2 key={key()}>{content}</h2> : level === 3 ? <h3 key={key()}>{content}</h3> : <h4 key={key()}>{content}</h4>,
      );
      i++;
      continue;
    }
    if (/^\s*\|/.test(line) && /^\s*\|[\s:|-]+\|\s*$/.test(lines[i + 1] ?? "")) {
      const cells = (row: string) => row.trim().replace(/^\||\|$/g, "").split("|").map((c) => c.trim());
      const head = cells(line);
      const rows: string[][] = [];
      i += 2;
      while (i < lines.length && /^\s*\|/.test(lines[i])) rows.push(cells(lines[i++]));
      const k = key();
      out.push(
        <div key={k} className="doc-table">
          <table>
            <thead>
              <tr>{head.map((c, j) => <th key={j}>{inline(c, `${k}-h${j}`)}</th>)}</tr>
            </thead>
            <tbody>
              {rows.map((r, ri) => (
                <tr key={ri}>{r.map((c, j) => <td key={j}>{inline(c, `${k}-${ri}-${j}`)}</td>)}</tr>
              ))}
            </tbody>
          </table>
        </div>,
      );
      continue;
    }
    const listItem = (l: string) => l.match(/^(\s*)([-*]|\d+\.)\s+(.*)$/);
    if (listItem(line)) {
      const items: Item[] = [];
      while (i < lines.length) {
        const m = listItem(lines[i]);
        if (m) items.push({ indent: m[1].length, ordered: /\d/.test(m[2]), text: m[3] });
        else if (lines[i].trim() !== "" && /^\s+/.test(lines[i]) && items.length > 0) items[items.length - 1].text += " " + lines[i].trim();
        else break;
        i++;
      }
      out.push(<div key={key()}>{renderList(items, key())}</div>);
      continue;
    }
    if (/^---+\s*$/.test(line)) {
      out.push(<hr key={key()} />);
      i++;
      continue;
    }
    if (/^>\s?/.test(line)) {
      const body: string[] = [];
      while (i < lines.length && /^>\s?/.test(lines[i])) body.push(lines[i++].replace(/^>\s?/, ""));
      out.push(<blockquote key={key()}>{inline(body.join(" "), key())}</blockquote>);
      continue;
    }
    const para: string[] = [];
    while (i < lines.length && lines[i].trim() !== "" && !/^(#{1,4}\s|\s*```|\s*\||\s*([-*]|\d+\.)\s|>)/.test(lines[i])) para.push(lines[i++]);
    if (para.length === 0) para.push(lines[i++]);
    out.push(<p key={key()}>{inline(para.join(" "), key())}</p>);
  }
  return out;
}
