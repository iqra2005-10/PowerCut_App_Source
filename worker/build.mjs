import { mkdir, readFile, writeFile, cp } from "node:fs/promises";
import { resolve } from "node:path";

const root = resolve(new URL("..", import.meta.url).pathname);
const html = await readFile(resolve(root, "dist/index.html"), "utf8");
const worker = await readFile(resolve(root, "worker/index.js"), "utf8");
if (!worker.includes('"__POWER_CUT_PAGE__"')) throw new Error("Worker page placeholder is missing.");
const out = resolve(root, "dist/server/index.js");
await mkdir(resolve(root, "dist/server"), { recursive: true });
await writeFile(out, worker.replace('"__POWER_CUT_PAGE__"', JSON.stringify(html)));
await mkdir(resolve(root, "dist/.openai/drizzle"), { recursive: true });
await cp(resolve(root, ".openai/hosting.json"), resolve(root, "dist/.openai/hosting.json"));
await cp(resolve(root, "migrations"), resolve(root, "dist/.openai/drizzle"), { recursive: true });
console.log("Built Worker, Sites manifest, frontend, and D1 migrations.");
