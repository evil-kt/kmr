import { resolve } from "node:path"
import { pathToFileURL, fileURLToPath } from "node:url"

if (!process.argv[2]) throw Error("Pass the path of a built evil-kt/kjs checkout")
const { generate } = await import(pathToFileURL(resolve(process.argv[2], "tool/api.mjs")))
const source = fileURLToPath(new URL("./catalog.ts", import.meta.url))
const { hints } = generate(source, {}, { idea: true })
console.log(JSON.stringify(hints, null, 2))
