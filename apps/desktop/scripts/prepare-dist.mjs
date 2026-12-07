#!/usr/bin/env node
// Cross-platform replacement of the `rm` / `mkdir` / `cp` shell commands of desktop:build-all
// (they do not exist in cmd.exe on Windows).
//
//   node apps/desktop/scripts/prepare-dist.mjs clean   remove dist/ and release/, recreate dist/
//   node apps/desktop/scripts/prepare-dist.mjs copy    copy the static files into dist/
import { copyFileSync, mkdirSync, rmSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const desktopRoot = join(dirname(fileURLToPath(import.meta.url)), '..')
const dist = join(desktopRoot, 'dist')
const release = join(desktopRoot, 'release')

const commands = {
  clean() {
    rmSync(dist, { recursive: true, force: true })
    rmSync(release, { recursive: true, force: true })
    mkdirSync(dist, { recursive: true })
  },
  copy() {
    mkdirSync(dist, { recursive: true })
    copyFileSync(join(desktopRoot, 'src', 'loader.html'), join(dist, 'loader.html'))
    copyFileSync(join(desktopRoot, 'src', 'setup.html'), join(dist, 'setup.html'))
    copyFileSync(join(desktopRoot, 'src', 'preferences.html'), join(dist, 'preferences.html'))
    copyFileSync(join(desktopRoot, 'assets', 'icon.png'), join(dist, 'icon.png'))
  },
}

const command = process.argv[2]
if (!command || !Object.hasOwn(commands, command)) {
  console.error(`Usage: prepare-dist.mjs <${Object.keys(commands).join('|')}>`)
  process.exit(1)
}
commands[command]()
