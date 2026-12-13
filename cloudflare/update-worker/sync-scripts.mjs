import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const dir = path.dirname(fileURLToPath(import.meta.url));
const repoScripts = path.resolve(dir, "../../scripts");
const repoDocs = path.resolve(dir, "../../docs");
const outDir = path.join(dir, "src/generated");
fs.mkdirSync(outDir, { recursive: true });

for (const name of ["install.ps1", "install.sh"]) {
  const src = path.join(repoScripts, name);
  const dst = path.join(outDir, name);
  let text = fs.readFileSync(src, "utf8").replace(/^\uFEFF/, "");
  if (name.endsWith(".sh")) {
    text = text.replace(/\r\n/g, "\n");
  }
  fs.writeFileSync(dst, text, "utf8");
}

const archSrc = path.join(repoDocs, "architecture.svg");
const archDst = path.join(outDir, "architecture.svg");
fs.writeFileSync(archDst, fs.readFileSync(archSrc, "utf8").replace(/^\uFEFF/, ""), "utf8");

console.log("Synced install.ps1, install.sh, and architecture.svg into src/generated/");
