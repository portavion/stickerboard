import { test } from "node:test";
import assert from "node:assert/strict";
import { initial, reduce, stickers, type Action } from "./scene.ts";
const play = (...events: Action[]) => events.reduce(reduce, initial);

test("each pick lands once, ignores competing taps and can be peeled off", () => {
  for (const sticker of stickers) {
    const sending = reduce(initial, { type: "pick", sticker });
    assert.deepEqual(sending.recents, []);
    assert.equal(reduce(sending, { type: "pick", sticker: "cat" }), sending);
    assert.equal(reduce(sending, { type: "abc" }), sending);
    const sent = reduce(sending, { type: "sent" });
    assert.deepEqual(sent.chat, { kind: "typing", sticker });
    assert.equal(reduce(sent, { type: "sent" }), sent);
    const removing = reduce(sent, { type: "remove" });
    assert.equal(reduce(removing, { type: "replay" }), removing);
    assert.deepEqual(reduce(removing, { type: "removed" }), {
      ...initial,
      recents: [sticker],
    });
  }
});
test("replay keeps unique recents in landing order", () => {
  const scene = play(
    ...(["frog", "cat", "frog"] as const).flatMap((sticker): Action[] => [
      { type: "pick", sticker },
      { type: "sent" },
      { type: "replay" },
    ]),
    { type: "shelf", shelf: "recents" },
  );
  assert.deepEqual(scene.recents, ["frog", "cat"]);
  assert.deepEqual(scene.chat, { kind: "picking", shelf: "recents" });
});
test("ABC skips sending and replay restores the library", () => {
  const typing = play({ type: "shelf", shelf: "favourites" }, { type: "abc" });
  assert.deepEqual(typing.chat, { kind: "typing", sticker: null });
  assert.equal(reduce(typing, { type: "remove" }), typing);
  assert.deepEqual(reduce(typing, { type: "replay" }), initial);
});
test("loose stickers peel and reapply independently", () => {
  const toggle = { type: "toggleLoose", id: "duck" } as const;
  const done = { type: "settledLoose", id: "duck" } as const;
  assert.equal(play(toggle, toggle).loose.duck.kind, "peeling");
  assert.equal(play(toggle, done, done).loose.duck.kind, "empty");
  assert.equal(play(toggle, done, toggle).loose.duck.kind, "applying");
  assert.deepEqual(
    play(toggle, { type: "abc" }, done, toggle, done),
    play({ type: "abc" }),
  );
});
