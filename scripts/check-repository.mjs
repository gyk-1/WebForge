import { execFileSync } from 'node:child_process'
import { readFileSync, existsSync, statSync } from 'node:fs'
import { resolve, relative, extname } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(fileURLToPath(new URL('..', import.meta.url)))
const names = execFileSync('git', ['ls-files', '-z', '--cached', '--others', '--exclude-standard'],
  { cwd: root, encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 }).split('\0').filter(Boolean)
const rules = [
  ['private-key', /-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----/],
  ['model-api-key', /\bsk-[A-Za-z0-9_-]{24,}\b/],
  ['tencent-access-id', /\bAKID[A-Za-z0-9]{28,}\b/],
  ['github-token', /\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{50,})\b/],
  ['aws-access-id', /\b(?:AKIA|ASIA)[A-Z0-9]{16}\b/],
]
const binary = new Set(['.png', '.jpg', '.jpeg', '.ico', '.gif', '.zip', '.jar', '.pdf', '.woff', '.woff2'])
let checked = 0
let failures = 0
for (const name of new Set(names)) {
  const path = resolve(root, name)
  if (relative(root, path).startsWith('..')) throw new Error('Git path escaped repository')
  if (!existsSync(path) || !statSync(path).isFile()) continue // staged move awaiting review
  if (/(?:^|\/)application-local\.yml$|(?:^|\/)\.env(?:\.local|\.production\.local)?$/.test(name)) {
    console.error(name + ': forbidden sensitive configuration path')
    failures++
  }
  if (binary.has(extname(name).toLowerCase())) continue
  const source = readFileSync(path, 'utf8')
  for (const [label, pattern] of rules) {
    if (pattern.test(source)) {
      console.error(name + ': possible ' + label + ' (matched value suppressed)')
      failures++
    }
  }
  checked++
}
if (failures) process.exitCode = 1
else console.log('Repository snapshot checked: ' + checked + ' text files; no configured credential patterns found.')
