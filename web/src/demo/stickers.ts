import type { Sticker } from "./scene";
const files = import.meta.glob<ImageMetadata>("../assets/stickers/*.png", {
  eager: true,
  import: "default",
});
/** Returns the local die-cut asset for a demo sticker. */
export function image(id: Sticker) {
  return files[`../assets/stickers/${id}.png`].src;
}
