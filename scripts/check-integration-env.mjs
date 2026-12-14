import { existsSync, statfsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { resolve } from 'node:path'
import { execFileSync } from 'node:child_process'

const env = process.env
const url = env.VUE_TASK_TEST_MYSQL_URL ?? ''
if (!/^jdbc:mysql:\/\/(?:localhost|127\.0\.0\.1):[0-9]+\/web_forge_vue_task_test_[a-f0-9]+(?:\?.*)?$/.test(url)) {
  throw new Error('Provide a disposable loopback VUE_TASK_TEST_MYSQL_URL; development databases are forbidden')
}
if (!env.VUE_TASK_TEST_MYSQL_USER) throw new Error('VUE_TASK_TEST_MYSQL_USER is required')
if (!env.VUE_TASK_TEST_REDIS_SERVER || !existsSync(env.VUE_TASK_TEST_REDIS_SERVER)) throw new Error('Redis server executable is required')
if (!env.VUE_BUILD_TEST_MODULES || !existsSync(resolve(env.VUE_BUILD_TEST_MODULES, 'vite/bin/vite.js'))) throw new Error('Installed Vue/Vite test modules are required')
if (env.VUE_BUILD_PROCESS_TESTS !== 'true') throw new Error('Set VUE_BUILD_PROCESS_TESTS=true for process lifecycle checks')
if (process.platform === 'win32') {
  // Fixed command only; avoid shell:true argument concatenation.
  execFileSync('cmd.exe', ['/d', '/s', '/c', 'npm.cmd --version'], { stdio: 'ignore', windowsHide: true })
} else {
  execFileSync('npm', ['--version'], { stdio: 'ignore' })
}
if (process.argv.includes('--with-rocketmq') &&
    (!env.VUE_MQ_TEST_HOME || !existsSync(resolve(env.VUE_MQ_TEST_HOME, 'lib/rocketmq-broker-5.3.3.jar')))) {
  throw new Error('Verified Apache RocketMQ 5.3.3 distribution required')
}
if (process.argv.includes('--with-rocketmq') && !/^[a-f0-9]{12}$/.test(env.VUE_MQ_TEST_SUFFIX ?? '')) {
  throw new Error('VUE_MQ_TEST_SUFFIX must be twelve random hexadecimal characters')
}
if (process.argv.includes('--with-rocketmq')) {
  const disk = statfsSync(tmpdir())
  if (disk.blocks <= 0 || disk.bavail / disk.blocks < 0.10) {
    throw new Error('Broker tests require at least 10% free space on the temporary-data volume; select another TMP/TEMP directory')
  }
}
console.log('Declared integration prerequisites found; database credentials were not printed.')
