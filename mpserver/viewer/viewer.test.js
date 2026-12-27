// Run the standalone viewer script against the markup it updates. Canvas drawing is a no-op.
const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");

const template = fs.readFileSync(__dirname + "/template.html", "utf8");
const demo = fs.readFileSync(__dirname + "/replay.html", "utf8");
const data = JSON.parse(demo.split("const DATA = ")[1].split(";\nconst $")[0]);

function render(frames, html = template, savedTurn) {
  const canvas = new Proxy({}, { get: () => () => {} });
  const elements = {};
  for (const [, id] of html.matchAll(/ id="([^"]+)"/g)) {
    elements[id] = { style: {}, getContext: () => canvas, addEventListener(name, action) { this[name] = action; } };
  }
  const script = html.split("<script>")[1].split("</script>")[0];
  vm.runInNewContext(script.replace("/*REPLAY_DATA*/null", "input"), {
    input: { ...data, frames, savedTurn },
    document: { getElementById: id => elements[id] },
    getComputedStyle: () => ({ getPropertyValue: () => "" }),
  });
  return elements;
}

test("legacy demo and current template both play the 80-turn recording", () => {
  for (const html of [demo, template]) {
    const ui = render(data.frames, html);
    assert.equal(ui.turnLabel.textContent, "Turn 80");
    assert.match(ui.stats.innerHTML, /Masked view: <b>1 ms/);
    assert.doesNotMatch(ui.chart.innerHTML, /NaN|undefined/);
    ui.slider.value = 0;
    ui.slider.input();
    assert.equal(ui.turnLabel.textContent, "Turn 0");
  }
});

function frame(turn, overrides = {}) {
  return { ...data.frames[0], turn, agentDecisions: [], offline: false, timings: null, ...overrides };
}

test("current timings plot finite values and preserve a zero seat measurement", () => {
  const timings = { turn: 0, aiMs: 11, seatMs: 0, turnMs: 7, saveMs: 2, saveBytes: 8192 };
  const ui = render([frame(0), frame(1, { timings })]);
  assert.doesNotMatch(ui.chart.innerHTML + ui.stats.innerHTML, /NaN|undefined|Infinity|Masked view/);
  assert.match(ui.stats.innerHTML, /Seat actions: <b>0 ms/);
  assert.match(ui.stats.innerHTML, /Turn processing: <b>7 ms/);
  assert.match(ui.stats.innerHTML, /8 KB/);
});

test("a lost frame does not move an order into an earlier turn", () => {
  const decision = { civ: "Rome", reasoning: "turn one", results: [] };
  const ui = render([frame(0), frame(2, { agentDecisions: [decision] })]);
  assert.match(ui.meta.textContent, /2 turns.*1 missing frame/);
  assert.match(ui.log.innerHTML, /Turn 1 &middot; Rome/);
  assert.equal(ui.turnLabel.textContent, "Turn 2");
  ui.slider.value = 0;
  ui.slider.input();
  assert.doesNotMatch(ui.log.innerHTML, /turn one/);
});

test("a missing final frame leaves the last recorded map visible with a warning", () => {
  const ui = render([frame(0), frame(1)], template, 2);
  assert.match(ui.meta.textContent, /2 turns.*1 missing frame/);
  assert.equal(ui.turnLabel.textContent, "Turn 1");
});

test("no surviving frames and a game at turn zero are distinct", () => {
  const empty = render([]);
  assert.equal(empty.play.disabled, true);
  assert.equal(empty.slider.disabled, true);
  assert.match(empty.meta.textContent, /No replay frames/);
  const initial = render([frame(0)]);
  assert.equal(initial.turnLabel.textContent, "Turn 0");
  assert.match(initial.meta.textContent, /0 turns/);
  assert.doesNotMatch(initial.meta.textContent, /missing/);
});

test("only the offline seat gets the AI label and new seats appear on the right turn", () => {
  const ui = render([
    frame(0, { seatModes: { Rome: null } }),
    frame(1, { seatModes: { Rome: "PLAN", Egypt: "AI" }, offline: true }),
  ]);
  assert.match(ui.log.innerHTML, /Turn 0: Egypt offline/);
  assert.doesNotMatch(ui.log.innerHTML, /Rome offline/);
  assert.match(ui.scores.innerHTML, /Egypt<span class="seat">AI/);
  assert.match(ui.legend.innerHTML, /Egypt \(seat\)/);
  ui.slider.value = 0;
  ui.slider.input();
  assert.doesNotMatch(ui.legend.innerHTML, /Egypt \(seat\)/);
  assert.doesNotMatch(ui.scores.innerHTML, /Egypt<span/);
  assert.match(render([frame(1, { offline: true })]).log.innerHTML, /seat offline/);
});
