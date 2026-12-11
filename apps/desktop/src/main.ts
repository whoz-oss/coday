import type { BrowserWindow as BrowserWindowType, App } from 'electron'
import type { ChildProcess } from 'child_process'
import {
  log,
  initLogger,
  findExecutable,
  setupStorageHandlers,
  setupEnv,
  startCodayServer,
  stopCodayServer,
  isServerResponsive,
  resolveCodayWebSpec,
  resolveLaunchCommand,
  createLoadingWindow,
  createMainWindow,
  mainWindowChrome,
  showErrorDialog,
  parseDeepLink,
  navigateToDeepLink,
  checkForUpdate,
  downloadInstaller,
  parseUpdateChannel,
  installerAssetName,
} from '@coday/desktop-core'

const { app, BrowserWindow, dialog, ipcMain, Menu, shell } = require('electron') as {
  app: App & { isQuitting?: boolean }
  BrowserWindow: typeof import('electron').BrowserWindow
  dialog: typeof import('electron').dialog
  ipcMain: typeof import('electron').ipcMain
  Menu: typeof import('electron').Menu
  shell: typeof import('electron').shell
}
const { join } = require('path') as typeof import('path')
const fs = require('fs') as typeof import('fs')

// ---------------------------------------------------------------------------
// App-specific constants
// ---------------------------------------------------------------------------

const PROTOCOL_NAME = 'coday'
// Express port of the PROD block of the port scheme (same as `npx @whoz-oss/coday-web`), fixed so the window origin
// and the OAuth redirect URI never move.
const CODAY_PORT = '3000'

const STORAGE_FILE = join(app.getPath('userData'), 'preferences.json')
const LOG_FILE = join(app.getPath('userData'), 'coday-desktop.log')

// ---------------------------------------------------------------------------
// Module state
// ---------------------------------------------------------------------------

let mainWindow: BrowserWindowType | null = null
let serverProcess: ChildProcess | null = null
let serverUrl: string | null = null
let pendingDeepLink: string | null = null
let storageHandlersRegistered = false
let isInitializing = false
let updateInProgress = false
let autoUpdateCheckScheduled = false

// Delay of the silent update check after the main window is shown
const AUTO_UPDATE_CHECK_DELAY_MS = 5000

// ---------------------------------------------------------------------------
// Logger init
// ---------------------------------------------------------------------------

initLogger(app, 'coday-desktop.log')

// ---------------------------------------------------------------------------
// Application menu
// ---------------------------------------------------------------------------

/**
 * Setup the native application menu: the full macOS menu on darwin, a minimal one elsewhere
 * (the macOS-only roles such as services/hide/front have no meaning on Windows).
 * AI provider keys are entered in the web wizard, so there is no Preferences entry.
 * The View menu must keep the zoom roles: this custom menu replaces Electron's default one, which carried them.
 */
function setupApplicationMenu(): void {
  const isMac = process.platform === 'darwin'
  const editMenu = {
    label: 'Edit',
    submenu: [
      { role: 'undo', label: 'Undo' },
      { role: 'redo', label: 'Redo' },
      { type: 'separator' },
      { role: 'cut', label: 'Cut' },
      { role: 'copy', label: 'Copy' },
      { role: 'paste', label: 'Paste' },
      { role: 'selectAll', label: 'Select All' },
    ],
  }
  const viewMenu = {
    label: 'View',
    submenu: [
      { role: 'reload', label: 'Reload' },
      { role: 'toggleDevTools', label: 'Toggle Developer Tools' },
      { type: 'separator' },
      { role: 'resetZoom', label: 'Actual Size' },
      { role: 'zoomIn', label: 'Zoom In' },
      { role: 'zoomOut', label: 'Zoom Out' },
      // Hidden aliases: depending on the keyboard layout, Cmd + arrives as Cmd = (QWERTY, no Shift)
      // or from the numpad; zoomIn alone only listens to 'Plus'.
      { role: 'zoomIn', accelerator: 'CommandOrControl+=', visible: false, acceleratorWorksWhenHidden: true },
      { role: 'zoomIn', accelerator: 'CommandOrControl+numadd', visible: false, acceleratorWorksWhenHidden: true },
      { role: 'zoomOut', accelerator: 'CommandOrControl+numsub', visible: false, acceleratorWorksWhenHidden: true },
      { type: 'separator' },
      { role: 'togglefullscreen', label: 'Toggle Full Screen' },
    ],
  }
  const template = isMac
    ? macMenuTemplate(editMenu, viewMenu)
    : [
        {
          label: 'File',
          submenu: [
            { label: 'Check for Updates…', click: () => void runUpdateCheck(true) },
            { type: 'separator' },
            { role: 'quit', label: 'Exit' },
          ],
        },
        editMenu,
        viewMenu,
        {
          label: 'Window',
          submenu: [
            { role: 'minimize', label: 'Minimize' },
            { role: 'close', label: 'Close' },
          ],
        },
      ]

  const menu = Menu.buildFromTemplate(template as any)
  Menu.setApplicationMenu(menu)
  log('INFO', 'Application menu setup complete')
}

function macMenuTemplate(editMenu: object, viewMenu: object): object[] {
  return [
    {
      label: 'Coday',
      submenu: [
        { role: 'about', label: 'About Coday' },
        { label: 'Check for Updates…', click: () => void runUpdateCheck(true) },
        { type: 'separator' },
        { role: 'services', label: 'Services' },
        { type: 'separator' },
        { role: 'hide', label: 'Hide Coday' },
        { role: 'hideOthers', label: 'Hide Others' },
        { role: 'unhide', label: 'Show All' },
        { type: 'separator' },
        { role: 'quit', label: 'Quit Coday' },
      ],
    },
    editMenu,
    viewMenu,
    {
      label: 'Window',
      submenu: [
        { role: 'minimize', label: 'Minimize' },
        { role: 'zoom', label: 'Zoom' },
        { type: 'separator' },
        { role: 'front', label: 'Bring All to Front' },
      ],
    },
  ]
}

// ---------------------------------------------------------------------------
// Updates
// ---------------------------------------------------------------------------

async function showInfoDialog(message: string, detail?: string): Promise<void> {
  const options = { type: 'info' as const, buttons: ['OK'], message, ...(detail ? { detail } : {}) }
  if (mainWindow) {
    await dialog.showMessageBox(mainWindow, options)
  } else {
    await dialog.showMessageBox(options)
  }
}

/**
 * Look for a newer installer of the running app's channel on GitHub releases and, on the user's confirmation,
 * download it, open it and quit so the installer can replace the app.
 * @param interactive true for the menu entry (always reports a result), false for the silent check at startup
 *   (only reports when an update is found)
 */
async function runUpdateCheck(interactive: boolean): Promise<void> {
  if (updateInProgress) {
    log('INFO', 'Update check or download already in progress, ignoring')
    return
  }
  updateInProgress = true

  try {
    if (!app.isPackaged) {
      log('INFO', 'Unpackaged run, update check skipped')
      if (interactive) await showInfoDialog('Updates are only available in the installed app')
      return
    }

    const currentVersion = app.getVersion()
    let update: Awaited<ReturnType<typeof checkForUpdate>>
    try {
      update = await checkForUpdate({ currentVersion })
    } catch (error) {
      log('ERROR', 'Update check failed:', error)
      if (interactive) {
        const message = error instanceof Error ? error.message : String(error)
        showErrorDialog(dialog, 'Coday - Update', `Could not check for updates: ${message}`)
      }
      return
    }

    if (!update) {
      if (interactive) {
        const supported = parseUpdateChannel(currentVersion) && installerAssetName(process.platform, currentVersion)
        await showInfoDialog(
          supported ? `Coday ${currentVersion} is up to date.` : 'Updates are not available for this build.'
        )
      }
      return
    }

    const options = {
      type: 'info' as const,
      buttons: ['Download and Install', 'Later'],
      defaultId: 0,
      cancelId: 1,
      message: `Coday ${update.version} is available`,
      detail: `You have ${currentVersion}. The installer will be downloaded to your Downloads folder, then Coday will quit to let it run.`,
    }
    const { response } = mainWindow
      ? await dialog.showMessageBox(mainWindow, options)
      : await dialog.showMessageBox(options)
    if (response !== 0) {
      log('INFO', 'Update postponed by the user')
      return
    }

    let file: string
    mainWindow?.setProgressBar(2)
    try {
      file = await downloadInstaller({
        url: update.downloadUrl,
        destPath: join(app.getPath('downloads'), update.assetName),
      })
    } catch (error) {
      log('ERROR', 'Installer download failed:', error)
      const message = error instanceof Error ? error.message : String(error)
      showErrorDialog(dialog, 'Coday - Update', `Download failed: ${message}`)
      return
    } finally {
      mainWindow?.setProgressBar(-1)
    }

    const openError = await shell.openPath(file)
    if (openError) {
      log('ERROR', 'Could not open the installer:', openError)
      showErrorDialog(dialog, 'Coday - Update', `Could not open the installer (${file}): ${openError}`)
      return
    }
    log('INFO', 'Installer opened, quitting to let it run:', file)
    app.quit()
  } finally {
    updateInProgress = false
  }
}

// ---------------------------------------------------------------------------
// Deep-link handling
// ---------------------------------------------------------------------------

function handleDeepLink(url: string): void {
  log('INFO', 'Handling deeplink:', url)
  try {
    const parsed = parseDeepLink(url, PROTOCOL_NAME)
    if (!parsed) {
      log('WARN', 'Invalid deeplink format:', url)
      return
    }
    const { projectName, threadId } = parsed
    log('INFO', 'Parsed deeplink - project:', projectName, 'thread:', threadId)

    if (!serverUrl || !mainWindow) {
      log('WARN', 'Server/window not ready yet, storing deeplink for later')
      pendingDeepLink = url
      return
    }

    navigateToDeepLink(mainWindow, serverUrl, projectName, threadId)
    pendingDeepLink = null
  } catch (error) {
    log('ERROR', 'Error handling deeplink:', error)
  }
}

// ---------------------------------------------------------------------------
// Window creation
// ---------------------------------------------------------------------------

function createWindow(): void {
  if (!serverUrl) {
    log('ERROR', 'Cannot create window: server URL not initialized')
    return
  }

  log('INFO', 'Creating main window with server URL:', serverUrl)

  const iconPath = join(__dirname, 'icon.png')
  const preloadPath = join(__dirname, 'preload.js')
  const desktopCss = fs.readFileSync(join(__dirname, 'desktop.css'), 'utf8')
  const chrome = mainWindowChrome(process.platform, true)
  const bodyClasses = chrome.bodyClasses.map((c) => JSON.stringify(c)).join(', ')

  mainWindow = createMainWindow(
    {
      BrowserWindow,
      ipcMain,
      serverUrl,
      iconPath,
      preloadPath,
      title: 'Coday',
      frameless: true,
      onWindowCreated: (win) => {
        const setFullScreenClass = (on: boolean): void => {
          void win.webContents.executeJavaScript(
            `document.body.classList.${on ? 'add' : 'remove'}('desktop-fullscreen')`
          )
        }
        win.webContents.on('did-finish-load', () => {
          void win.webContents.executeJavaScript(`document.body.classList.add(${bodyClasses})`)
          if (win.isFullScreen()) setFullScreenClass(true)
          void win.webContents.insertCSS(desktopCss)
        })
        // No traffic lights in full screen: the stylesheet drops the reserved inset
        win.on('enter-full-screen', () => setFullScreenClass(true))
        win.on('leave-full-screen', () => setFullScreenClass(false))
      },
    },
    () => {
      if (pendingDeepLink) {
        log('INFO', 'Processing pending deeplink:', pendingDeepLink)
        handleDeepLink(pendingDeepLink)
      }
    }
  )

  // Setup menu after window is created
  setupApplicationMenu()

  // Silent update check, once per launch (not again when the macOS window is recreated)
  if (!autoUpdateCheckScheduled) {
    autoUpdateCheckScheduled = true
    mainWindow.once('ready-to-show', () => {
      setTimeout(() => void runUpdateCheck(false), AUTO_UPDATE_CHECK_DELAY_MS)
    })
  }

  mainWindow.on('closed', () => {
    log('INFO', 'Main window closed')
    mainWindow = null
  })
}

// ---------------------------------------------------------------------------
// Initialize
// ---------------------------------------------------------------------------

async function initialize(): Promise<void> {
  if (isInitializing) {
    log('INFO', 'Initialization already in progress, ignoring duplicate call')
    return
  }
  isInitializing = true
  let loadingWindow: BrowserWindowType | null = null

  try {
    log('INFO', 'Initializing Coday...')
    const isWindows = process.platform === 'win32'

    // Setup storage handlers (once)
    if (!storageHandlersRegistered) {
      storageHandlersRegistered = true
      setupStorageHandlers(ipcMain, STORAGE_FILE, LOG_FILE)
    }

    // Show loading window
    loadingWindow = createLoadingWindow(BrowserWindow, join(__dirname, 'icon.png'), join(__dirname, 'loader.html'))

    // Find node (required by coday-web, Node.js 22+)
    const nodePath = findExecutable('node')
    if (!nodePath) {
      const error: any = new Error(
        isWindows
          ? 'Node.js not found. Please install Node.js 22 or later from https://nodejs.org/ or with: winget install OpenJS.NodeJS.LTS'
          : 'Node.js not found. Please install Node.js 22 or later from https://nodejs.org/ or use a package manager like Homebrew.'
      )
      error.userFacing = true
      throw error
    }
    log('INFO', 'Using node at:', nodePath)

    // Launch like `pnpm dlx @whoz-oss/coday-web@<version>`, with npx as fallback
    const pnpmPath = findExecutable('pnpm')
    const npxPath = findExecutable('npx')
    const launch = resolveLaunchCommand({ pnpmPath, npxPath, spec: resolveCodayWebSpec(app) })
    if (!launch) {
      const error: any = new Error(
        isWindows
          ? 'pnpm (or npx) not found. Please install pnpm with: npm i -g pnpm@10'
          : 'pnpm (or npx) not found. Please reinstall Coday Desktop, or install pnpm with: npm i -g pnpm@10'
      )
      error.userFacing = true
      throw error
    }
    log('INFO', `Launching Coday web via ${launch.via}:`, launch.command)

    // Start the Coday server
    const result = await startCodayServer({
      appName: 'Coday',
      port: CODAY_PORT,
      command: launch.command,
      serverArgs: launch.args,
      cwd: app.getPath('temp'),
      env: setupEnv(),
    })
    serverUrl = result.serverUrl
    serverProcess = result.serverProcess

    // Create the main window
    createWindow()

    // Close loading window after main window is shown
    if (mainWindow) {
      mainWindow.once('ready-to-show', () => {
        if (loadingWindow) {
          loadingWindow.close()
          loadingWindow = null
        }
      })
    }
  } catch (error) {
    log('ERROR', 'Failed to initialize application:', error)
    if (loadingWindow) loadingWindow.close()

    const errorMessage = error instanceof Error ? error.message : String(error)
    const isUserFacing = error && typeof error === 'object' && (error as any).userFacing

    if (isUserFacing) {
      showErrorDialog(dialog, 'Coday - Startup Error', errorMessage)
    } else {
      showErrorDialog(
        dialog,
        'Coday - Unexpected Error',
        `An unexpected error occurred while starting Coday:\n\n${errorMessage}\n\nPlease check the console logs for more details.`
      )
    }

    app.quit()
  } finally {
    isInitializing = false
  }
}

// ---------------------------------------------------------------------------
// Protocol registration & single instance
// ---------------------------------------------------------------------------

if (process.defaultApp) {
  if (process.argv.length >= 2) {
    app.setAsDefaultProtocolClient(PROTOCOL_NAME, process.execPath, [require('path').resolve(process.argv[1])])
  }
} else {
  app.setAsDefaultProtocolClient(PROTOCOL_NAME)
}
log('INFO', 'Registered protocol handler for:', PROTOCOL_NAME)

// Handle deeplinks on macOS
app.on('open-url', (event, url) => {
  event.preventDefault()
  log('INFO', 'Received deeplink (macOS):', url)
  handleDeepLink(url)
})

// Handle single instance lock for Windows/Linux deeplinks
const gotTheLock = app.requestSingleInstanceLock()
if (!gotTheLock) {
  log('INFO', 'Another instance is already running, quitting')
  app.quit()
} else {
  app.on('second-instance', (_event: any, commandLine: any) => {
    log('INFO', 'Second instance detected, command line:', commandLine)
    const url = commandLine.find((arg: any) => arg.startsWith(`${PROTOCOL_NAME}://`))
    if (url) {
      log('INFO', 'Found deeplink in second instance:', url)
      handleDeepLink(url)
    }
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore()
      mainWindow.show()
      mainWindow.focus()
    }
  })
}

// ---------------------------------------------------------------------------
// App lifecycle
// ---------------------------------------------------------------------------

void app.whenReady().then(() => void initialize())

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') {
    stopCodayServer(serverProcess)
    app.quit()
  }
})

app.on('activate', async () => {
  log('INFO', 'App activated')

  if (isInitializing) {
    log('INFO', 'Initialization in progress, nothing to do')
    return
  }

  if (mainWindow) {
    if (mainWindow.isMinimized()) mainWindow.restore()
    mainWindow.show()
    log('INFO', 'Showing existing window')
  } else if (serverUrl && serverProcess) {
    log('INFO', 'Checking if server is still responsive...')
    const isResponsive = await isServerResponsive(serverUrl)
    if (isResponsive) {
      log('INFO', 'Server is responsive, recreating window')
      createWindow()
    } else {
      log('WARN', 'Server not responsive, reinitializing')
      stopCodayServer(serverProcess)
      serverProcess = null
      serverUrl = null
      void initialize()
    }
  } else {
    log('INFO', 'No window or server, reinitializing')
    void initialize()
  }
})

app.on('before-quit', () => {
  log('INFO', 'App quitting, stopping server')
  app.isQuitting = true
  stopCodayServer(serverProcess)
})

process.on('uncaughtException', (error: Error) => {
  log('ERROR', 'Uncaught exception:', error)
  showErrorDialog(
    dialog,
    'Coday - Fatal Error',
    `A fatal error occurred:\n\n${error.message}\n\nThe application will now close.`
  )
  stopCodayServer(serverProcess)
  app.quit()
})
