import { spawnSync } from 'node:child_process'
import { join } from 'node:path'

const [major, minor, patch] = process.versions.node.split('.').map(Number)
if (!((major === 22 && (minor > 22 || (minor === 22 && patch >= 2))) || (major === 24 && minor >= 15) || major >= 26)) {
  throw new Error('Use Node ^22.22.2, ^24.15.0 or >=26.0.0, as declared by the frontend')
}
const java = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
  : 'java'
const version = spawnSync(java, ['-version'], { encoding: 'utf8' })
if (version.error || version.status !== 0) throw new Error('Cannot execute selected JAVA_HOME')
const match = (version.stdout + version.stderr).match(/version "(\d+)/)
if (!match || Number(match[1]) !== 21) throw new Error('Set JAVA_HOME to JDK 21 before invoking Maven Wrapper')
console.log('Toolchain checked: Node ' + process.versions.node + ', Java 21 selected for Maven.')
