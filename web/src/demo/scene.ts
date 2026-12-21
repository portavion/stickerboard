export const stickers = [
  "frog",
  "ramen",
  "duck",
  "cat",
  "corgi",
  "otter",
  "pizza",
  "penguin",
  "mushroom",
  "matcha",
  "cactus",
  "croissant",
] as const;

export type Sticker = (typeof stickers)[number];
export type Shelf = "library" | "favourites" | "recents";
export type LooseId = "corgi" | "duck" | "croissant";

export type Chat =
  | { kind: "picking"; shelf: Shelf }
  | { kind: "sending"; sticker: Sticker }
  | { kind: "typing"; sticker: Sticker | null }
  | { kind: "removing"; sticker: Sticker };

export type Loose =
  | { kind: "stuck" }
  | { kind: "peeling" }
  | { kind: "empty" }
  | { kind: "applying" };

export type Scene = {
  chat: Chat;
  loose: Record<LooseId, Loose>;
  recents: readonly Sticker[];
};

export type Action =
  | { type: "shelf"; shelf: Shelf }
  | { type: "pick"; sticker: Sticker }
  | { type: "sent" }
  | { type: "abc" }
  | { type: "replay" }
  | { type: "remove" }
  | { type: "removed" }
  | { type: "toggleLoose"; id: LooseId }
  | { type: "settledLoose"; id: LooseId };
export const initial: Scene = {
  chat: { kind: "picking", shelf: "library" },
  loose: {
    corgi: { kind: "stuck" },
    duck: { kind: "stuck" },
    croissant: { kind: "stuck" },
  },
  recents: [],
};

/** Advances one chat or loose sticker, ignoring events outside its current phase. */
export function reduce(scene: Scene, action: Action): Scene {
  const { chat, loose, recents } = scene;
  const picker = { kind: "picking", shelf: "library" } as const;
  switch (action.type) {
    case "toggleLoose":
    case "settledLoose": {
      const kind = loose[action.id].kind;
      const next: Partial<Record<Loose["kind"], Loose["kind"]>> =
        action.type === "toggleLoose"
          ? { stuck: "peeling", empty: "applying" }
          : { peeling: "empty", applying: "stuck" };
      const phase = next[kind];
      return phase
        ? { ...scene, loose: { ...loose, [action.id]: { kind: phase } } }
        : scene;
    }
    case "pick":
      return chat.kind === "picking"
        ? { ...scene, chat: { kind: "sending", sticker: action.sticker } }
        : scene;
    case "sent":
      return chat.kind === "sending"
        ? {
            ...scene,
            chat: { kind: "typing", sticker: chat.sticker },
            recents: [
              chat.sticker,
              ...recents.filter((id) => id !== chat.sticker),
            ],
          }
        : scene;
    case "shelf":
      return chat.kind === "picking"
        ? { ...scene, chat: { ...chat, shelf: action.shelf } }
        : scene;
    case "abc":
      return chat.kind === "picking"
        ? { ...scene, chat: { kind: "typing", sticker: null } }
        : scene;
    case "replay":
      return chat.kind === "typing" ? { ...scene, chat: picker } : scene;
    case "remove":
      return chat.kind === "typing" && chat.sticker
        ? { ...scene, chat: { kind: "removing", sticker: chat.sticker } }
        : scene;
    case "removed":
      return chat.kind === "removing" ? { ...scene, chat: picker } : scene;
  }
}
