import { defineConfig } from "astro/config";
import solid from "@astrojs/solid-js";
export default defineConfig({
  site: "https://sticker.portavion.net",
  output: "static",
  trailingSlash: "ignore",
  build: { format: "directory" },
  integrations: [solid()],
});
