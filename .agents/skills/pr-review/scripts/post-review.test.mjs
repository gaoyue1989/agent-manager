import test from "node:test";
import assert from "node:assert/strict";

import { buildPayload, commentableLines, parseSpec, validateComments } from "./post-review.mjs";

const specWithTwoComments = `<!-- review:body -->
## CR 结论

建议修复 P1 后再合并。存量问题见 \`src/main/Foo.java:465\`。

<!-- review:comment path="src/main/New.java" line="313" -->
**P1-1**：\`INSERT IGNORE\` 留下 S 锁，" s3 " 也会出问题。
<!-- review:comment path="charts/x/templates/deployment.yaml" line="2" -->
**P2-1**：归一化分叉。

`;

const unifiedDiff = `diff --git a/src/a/New.java b/src/a/New.java
new file mode 100644
index 0000000..1111111
--- /dev/null
+++ b/src/a/New.java
@@ -0,0 +1,3 @@
+one
+two
+three
diff --git a/src/b/Mod.go b/src/b/Mod.go
index 2222222..3333333 100644
--- a/src/b/Mod.go
+++ b/src/b/Mod.go
@@ -10,4 +10,6 @@ func f() {
 ctx
+add1
+add2
 ctx
 ctx
 ctx
@@ -40,3 +42,4 @@ func g() {
 ctx
+add3
 ctx
 ctx
diff --git a/src/c/Del.txt b/src/c/Del.txt
deleted file mode 100644
index 4444444..0000000
--- a/src/c/Del.txt
+++ /dev/null
@@ -1,2 +0,0 @@
-gone1
-gone2
diff --git a/src/d/Old.md b/src/d/Renamed.md
similarity index 100%
rename from src/d/Old.md
rename to src/d/Renamed.md
`;

function linesOf(map, path) {
  return [...map.get(path)].sort((a, b) => a - b);
}

test("parseSpec 提取 body 与各条行级评论，并去掉段首尾空白", () => {
  const spec = parseSpec(specWithTwoComments);

  assert.equal(spec.body, "## CR 结论\n\n建议修复 P1 后再合并。存量问题见 `src/main/Foo.java:465`。");
  assert.deepEqual(spec.comments.map(c => [c.path, c.line]), [
    ["src/main/New.java", 313],
    ["charts/x/templates/deployment.yaml", 2],
  ]);
  assert.equal(spec.comments[0].body, "**P1-1**：`INSERT IGNORE` 留下 S 锁，\" s3 \" 也会出问题。");
  assert.equal(spec.comments[1].body, "**P2-1**：归一化分叉。");
});

test("parseSpec 接受没有行级评论、只有 body 的 spec", () => {
  const spec = parseSpec("<!-- review:body -->\n只发总结。\n");

  assert.equal(spec.body, "只发总结。");
  assert.deepEqual(spec.comments, []);
});

test("parseSpec 不把正文里的普通 HTML 注释当成标记", () => {
  const spec = parseSpec("<!-- review:body -->\n正文 <!-- note --> 结尾\n");

  assert.equal(spec.body, "正文 <!-- note --> 结尾");
});

test("parseSpec 对缺 body 标记抛错", () => {
  assert.throws(() => parseSpec("没有标记的正文\n"), /review:body/);
});

test("parseSpec 对行级评论缺 path 或 line 抛错", () => {
  assert.throws(
    () => parseSpec('<!-- review:body -->\nb\n<!-- review:comment line="2" -->\nc\n'),
    /path.*line/,
  );
  assert.throws(
    () => parseSpec('<!-- review:body -->\nb\n<!-- review:comment path="a" -->\nc\n'),
    /path.*line/,
  );
});

test("parseSpec 对行号非正整数抛错", () => {
  assert.throws(
    () => parseSpec('<!-- review:body -->\nb\n<!-- review:comment path="a" line="0" -->\nc\n'),
    /正整数/,
  );
});

test("parseSpec 对空 body 或空评论正文抛错", () => {
  assert.throws(() => parseSpec("<!-- review:body -->\n\n"), /body/);
  assert.throws(
    () => parseSpec('<!-- review:body -->\nb\n<!-- review:comment path="a" line="2" -->\n\n'),
    /a:2/,
  );
});

test("parseSpec 对拼写错误的 review 标记抛错", () => {
  assert.throws(
    () => parseSpec("<!-- review:body -->\nb\n<!-- review:coment path=\"a\" line=\"2\" -->\nc\n"),
    /review:coment/,
  );
});

test("commentableLines 给新增文件标出全部行", () => {
  const map = commentableLines(unifiedDiff);

  assert.deepEqual(linesOf(map, "src/a/New.java"), [1, 2, 3]);
});

test("commentableLines 只给修改文件的 hunk 覆盖的新文件行，hunk 之间不可评论", () => {
  const map = commentableLines(unifiedDiff);

  assert.deepEqual(linesOf(map, "src/b/Mod.go"), [10, 11, 12, 13, 14, 15, 42, 43, 44, 45]);
});

test("commentableLines 不收录已删除文件，重命名取新路径", () => {
  const map = commentableLines(unifiedDiff);

  assert.equal(map.has("src/c/Del.txt"), false);
  assert.equal(map.has("src/d/Renamed.md"), false);
});

test("commentableLines 对单行 hunk 省略行数的情况按一行处理", () => {
  const diff = `--- a/x.txt
+++ b/x.txt
@@ -5 +5 @@
-old
+new
`;

  assert.deepEqual(linesOf(commentableLines(diff), "x.txt"), [5]);
});

test("validateComments 对全部落在 hunk 内的评论返回空", () => {
  const spec = {
    body: "b",
    comments: [{ path: "src/a/New.java", line: 2, body: "c" }, { path: "src/b/Mod.go", line: 45, body: "c" }],
  };

  assert.deepEqual(validateComments(spec, commentableLines(unifiedDiff)), []);
});

test("validateComments 把 hunk 外的行与不在 diff 里的路径都列出来", () => {
  const spec = {
    body: "b",
    comments: [
      { path: "src/b/Mod.go", line: 30, body: "c" },
      { path: "src/main/Foo.java", line: 465, body: "c" },
      { path: "src/a/New.java", line: 1, body: "c" },
    ],
  };

  const violations = validateComments(spec, commentableLines(unifiedDiff));

  assert.equal(violations.length, 2);
  assert.match(violations[0], /src\/b\/Mod\.go:30/);
  assert.match(violations[0], /15/);
  assert.match(violations[1], /src\/main\/Foo\.java:465/);
});

test("validateComments 对 hunk 外但紧邻的行提示最近的可评论行", () => {
  const spec = { body: "b", comments: [{ path: "src/a/New.java", line: 5, body: "c" }] };
  const violations = validateComments(spec, commentableLines(unifiedDiff));

  assert.match(violations[0], /src\/a\/New\.java:5/);
  assert.match(violations[0], /3/);
});

test("buildPayload 产出 GitHub create-review 接口的形状", () => {
  const spec = parseSpec(specWithTwoComments);

  const payload = buildPayload(spec, "c399ffe97e54a045e3fbada3f217570084af91ef", "COMMENT");

  assert.equal(payload.commit_id, "c399ffe97e54a045e3fbada3f217570084af91ef");
  assert.equal(payload.event, "COMMENT");
  assert.equal(payload.body, spec.body);
  assert.deepEqual(payload.comments, [
    { path: "src/main/New.java", line: 313, side: "RIGHT", body: spec.comments[0].body },
    { path: "charts/x/templates/deployment.yaml", line: 2, side: "RIGHT", body: spec.comments[1].body },
  ]);
});
