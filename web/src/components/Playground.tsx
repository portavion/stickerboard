import { createSignal, createMemo, For, onCleanup, Show } from "solid-js";
import { animate, type AnimationPlaybackControls } from "motion";
import {
  initial,
  reduce,
  stickers,
  type Action,
  type LooseId,
  type Shelf,
  type Sticker,
} from "../demo/scene";
import { image } from "../demo/stickers";
import "../styles/playground.css";

const keyboardRows: readonly (readonly string[])[] = [
  [..."QWERTYUIOP"],
  [..."ASDFGHJKL"],
  ["⇧", ..."ZXCVBNM", "⌫"],
  ["?123", ",", "|", ".", "↵"],
];
const shelves = {
  favourites: "M12 3 15 9 22 10 17 15 18 22 12 19 6 22 7 15 2 10 9 9Z",
  recents: "M12 3a9 9 0 1 0 .01 0M12 7v5l4 2",
  library: "M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z",
};
const favourites: Sticker[] = ["frog", "duck", "corgi", "matcha"];
const reduced = () =>
  window.matchMedia("(prefers-reduced-motion: reduce)").matches;

function Cutout(props: { id: Sticker }) {
  return (
    <span class="cutout" style={{ "--art": `url("${image(props.id)}")` }}>
      <img src={image(props.id)} alt="" />
      <span class="fold" />
    </span>
  );
}

/** Renders the local keyboard demonstration and independently peelable stickers. */
export default function Playground() {
  const [scene, setScene] = createSignal(initial);
  const dispatch = (action: Action) =>
    setScene((state) => reduce(state, action));
  const chat = () => scene().chat;
  const shelf = createMemo<Shelf>((previous) => {
    const current = chat();
    return current.kind === "picking" ? current.shelf : previous;
  }, "library");
  const tiles = () =>
    shelf() === "library"
      ? stickers
      : shelf() === "recents"
        ? scene().recents
        : favourites;
  const outgoing = () => {
    const current = chat();
    return current.kind === "typing" || current.kind === "removing"
      ? current.sticker
      : null;
  };
  const typing = () => chat().kind === "typing" || chat().kind === "removing";
  let stage!: HTMLDivElement,
    slot!: HTMLDivElement,
    keys!: HTMLDivElement,
    replay!: HTMLButtonElement,
    grid!: HTMLDivElement;
  const active = new Set<AnimationPlaybackControls>();
  async function run(control: AnimationPlaybackControls) {
    active.add(control);
    await control.finished;
    active.delete(control);
  }
  onCleanup(() => active.forEach((control) => control.stop()));

  async function slap(node: HTMLElement) {
    node.getAnimations().forEach((animation) => animation.cancel());
    await run(
      animate(
        node,
        { x: 0, y: 0, rotate: 0, opacity: 1, scale: [1.1, 0.94] },
        { duration: 0.08 },
      ),
    );
    await run(
      animate(
        node,
        { scale: 1 },
        { type: "spring", stiffness: 520, damping: 24, mass: 0.75 },
      ),
    );
  }
  async function peel(node: HTMLElement) {
    node.classList.add("curl");
    await run(
      animate(
        node,
        { x: 22, y: -32, rotate: 12, opacity: [1, 1, 0], scale: 0.78 },
        { duration: 0.24 },
      ),
    );
    node.classList.remove("curl");
  }
  async function toggle(id: LooseId, node: HTMLElement) {
    const before = scene();
    dispatch({ type: "toggleLoose", id });
    if (before === scene()) return;
    const peeling = scene().loose[id].kind === "peeling";
    if (!reduced()) {
      if (peeling) await peel(node);
      else await slap(node);
    }
    dispatch({ type: "settledLoose", id });
    if (peeling) node.getAnimations().forEach((animation) => animation.cancel());
  }
  function lift(node: HTMLElement, up: boolean) {
    if (!reduced() && chat().kind === "picking")
      void run(
        animate(
          node,
          { rotate: up ? -3 : 0, y: up ? -3 : 0, scale: 1 },
          { duration: 0.12 },
        ),
      );
  }
  function showKeys() {
    if (!reduced())
      void run(
        animate(
          keys,
          { y: [14, 0] },
          { type: "spring", stiffness: 400, damping: 30 },
        ),
      );
  }
  async function send(id: Sticker, tile: HTMLButtonElement) {
    if (chat().kind !== "picking") return;
    dispatch({ type: "pick", sticker: id });
    if (!reduced()) {
      const start = tile.getBoundingClientRect(),
        end = slot.getBoundingClientRect(),
        base = stage.getBoundingClientRect();
      const copy = tile.firstElementChild!.cloneNode(true) as HTMLElement;
      copy.classList.add("flight", "curl");
      Object.assign(copy.style, {
        left: start.left - base.left + "px",
        top: start.top - base.top + "px",
        width: start.width + "px",
        height: start.height + "px",
      });
      stage.append(copy);
      tile.style.visibility = "hidden";
      await run(
        animate(
          copy,
          { scale: [1, 0.88, 0.88] },
          { duration: 0.12, times: [0, 0.75, 1] },
        ),
      );
      const dx = end.left - start.left + (end.width - start.width) / 2;
      const dy = end.top - start.top + (end.height - start.height) / 2;
      const size = end.width / start.width;
      const flight = run(
        animate(
          copy,
          {
            x: [0, dx * 0.55, dx],
            y: [0, dy * 0.5 - 42, dy],
            rotate: [0, 9, 0],
            scale: [0.88, size, size * 1.1],
          },
          { duration: 0.22, ease: "easeOut" },
        ),
      );
      copy.classList.remove("curl");
      stage.classList.add("switching");
      showKeys();
      await flight;
      copy.remove();
      tile.style.visibility = "";
      tile.style.removeProperty("transform");
    }
    dispatch({ type: "sent" });
    stage.classList.remove("switching");
    replay.focus({ preventScroll: true });
    if (!reduced()) await slap(slot.firstElementChild as HTMLElement);
  }
  async function restore(node?: HTMLButtonElement) {
    if (chat().kind !== "typing") return;
    if (node) {
      dispatch({ type: "remove" });
      if (!reduced()) await peel(node);
      dispatch({ type: "removed" });
    } else dispatch({ type: "replay" });
    grid.querySelector("button")?.focus({ preventScroll: true });
  }
  return (
    <>
      <div class="chat" ref={stage} role="group" aria-label="Try stickerboard">
        <div class="conversation">
          <span class="bubble">Coffee later?</span>
          <div class="slot" ref={slot}>
            <Show when={outgoing()} keyed>
              {(id) => (
                <button
                  aria-label={`Peel off ${id} from demo`}
                  onClick={(e) => restore(e.currentTarget)}
                >
                  <Cutout id={id} />
                </button>
              )}
            </Show>
          </div>
          <div class="composer" aria-hidden="true">
            <span>＋</span>Message<span>☺</span>
          </div>
        </div>
        <div class="board" id="keyboard" tabindex="-1">
          <div class="picker" hidden={typing()}>
            <div class="toolbar">
              <button
                class="abc"
                onClick={() => {
                  if (chat().kind !== "picking") return;
                  dispatch({ type: "abc" });
                  showKeys();
                  replay.focus({ preventScroll: true });
                }}
              >
                ABC
              </button>
              <For each={["favourites", "recents", "library"] as const}>
                {(name) => (
                  <button
                    aria-label={name}
                    aria-pressed={shelf() === name}
                    onClick={() => dispatch({ type: "shelf", shelf: name })}
                  >
                    <svg
                      viewBox="0 0 24 24"
                      width="22"
                      fill="none"
                      stroke="currentColor"
                      stroke-width="2"
                      stroke-linejoin="round"
                    >
                      <path d={shelves[name]} />
                    </svg>
                  </button>
                )}
              </For>
            </div>
            <div class="grid" ref={grid}>
              <For
                each={tiles()}
                fallback={<span>Stickers you try will appear here.</span>}
              >
                {(id) => (
                  <button
                    aria-label={`Send ${id === "frog" ? "strawberry frog" : id} sticker`}
                    onPointerEnter={(e) => lift(e.currentTarget, true)}
                    onPointerLeave={(e) => lift(e.currentTarget, false)}
                    onFocus={(e) => lift(e.currentTarget, true)}
                    onBlur={(e) => lift(e.currentTarget, false)}
                    onClick={(e) => send(id, e.currentTarget)}
                  >
                    <Cutout id={id} />
                  </button>
                )}
              </For>
            </div>
          </div>
          <div class="keys" ref={keys} hidden={!typing()}>
            <button ref={replay} onClick={() => restore()}>
              Try another sticker
            </button>
            <For each={keyboardRows}>
              {(row) => (
                <div aria-hidden="true">
                  <For each={row}>
                    {(key) => (
                      <span
                        classList={{
                          space: key === "|",
                          wide: key === "?123" || key === "⇧" || key === "⌫" || key === "↵",
                        }}
                      >
                        {key === "|" ? "" : key}
                      </span>
                    )}
                  </For>
                </div>
              )}
            </For>
          </div>
        </div>
        <span class="sr" role="status" aria-live="polite">
          {typing()
            ? outgoing()
              ? `${outgoing()![0].toUpperCase()}${outgoing()!.slice(1)} added. Back to typing.`
              : "Back to typing."
            : "Tap a sticker"}
        </span>
      </div>
      <For each={["corgi", "duck", "croissant"] as const}>
        {(id) => {
          const empty = () => scene().loose[id].kind === "empty";
          return (
            <button
              class={`loose ${id}`}
              classList={{ empty: empty() }}
              aria-label={`${empty() ? "Stick back" : "Peel off"} ${id}`}
              style={{ "--art": `url("${image(id)}")` }}
              onClick={(e) =>
                toggle(id, e.currentTarget.firstElementChild as HTMLElement)
              }
            >
              <Cutout id={id} />
            </button>
          );
        }}
      </For>
    </>
  );
}
