"""Remote smoke test for an isolated English API 31 AVD (1280x720, density 160).

Use the ARM64 candidate, default tabs, no games/media, at least one launchable
app, and no Termux. Runs from the launcher's Home screen. No installs, clearing
data, permission grants, or account entry. Do not use a personal profile.
"""
import argparse
import os
import re
import subprocess
import time
from xml.etree import ElementTree

PACKAGE = 'tv.orbit.shield'
BACK, UP, DOWN, LEFT, RIGHT, OK = 4, 19, 20, 21, 22, 23


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True, help='Disposable emulator, e.g. emulator-5554')
    parser.add_argument('--check-ime', action='store_true',
                        help='Require the Android TV software keyboard to open, close and reopen')
    parser.add_argument('--languages', action='store_true',
                        help='Change the app language to Russian, Spanish and back to English')
    args = parser.parse_args()
    if not re.fullmatch(r'emulator-\d+', args.serial):
        parser.error('An emulator serial is required')

    def adb(*command):
        return subprocess.check_output(
            [os.environ.get('ADB', 'adb'), '-s', args.serial, *command], timeout=14, text=True
        ).strip()

    if adb('shell', 'getprop', 'ro.kernel.qemu') != '1':
        parser.error('An emulator is required')
    picker = adb('shell', 'cmd', 'package', 'resolve-activity', '--brief',
                 '-a', 'android.intent.action.OPEN_DOCUMENT_TREE')
    no_picker = 'frameworkpackagestubs/' in picker or 'No activity found' in picker

    def keys(*codes):
        for code in codes:
            adb('shell', 'input', 'keyevent', str(code))
            time.sleep(0.19)

    def expect_keyboard(shown):
        if not args.check_ime:
            return
        state = 'true' if shown else 'false'
        if f'mInputShown={state}' not in adb('shell', 'dumpsys', 'input_method'):
            raise RuntimeError(f'expected keyboard shown={state}')
        print(f'PASS keyboard shown={state}', flush=True)

    def labels(root):
        return {label for node in root.iter('node') if node.get('password') != 'true'
                for label in (node.get('text'), node.get('content-desc')) if label}

    def expect(step, focus=None, present=(), absent=()):
        time.sleep(0.45)
        raw = adb('exec-out', 'uiautomator', 'dump', '/dev/tty')
        xml = raw.partition('</hierarchy>')[0] + '</hierarchy>'
        root = ElementTree.fromstring(xml)
        if root.find(f".//node[@package='{PACKAGE}']") is None:
            raise RuntimeError(f'{step}: launcher not in foreground')
        current = root.find(".//node[@focused='true']")
        texts = labels(root)
        if focus and (current is None or focus not in labels(current)):
            raise RuntimeError(f'{step}: expected focus on {focus!r}')
        for text in present:
            if text not in texts:
                raise RuntimeError(f'{step}: {text!r} not found')
        for text in absent:
            if text in texts:
                raise RuntimeError(f'{step}: unexpected {text!r}')
        print(f'PASS {step}', flush=True)

    expect('launcher', present=['HOME', 'LIBRARY', 'MEDIA', 'Settings'])
    keys(UP, RIGHT, OK)
    expect('empty library', 'Add games', absent=['Hold · options'])
    keys(UP)
    expect('up to search', 'Search')
    keys(RIGHT, RIGHT)
    expect('folders', 'Folders')
    # The collection action sits between the toolbar and the notice.
    keys(OK, DOWN, DOWN)
    expect('focus notice', 'Close', present=['Add a game or folder to see it here.'])
    keys(BACK)
    expect('return from notice', 'Add games', absent=['Close'])
    keys(BACK)
    time.sleep(0.45)
    keys(UP, RIGHT, RIGHT, OK)
    expect('empty media', 'Manage media', absent=['Hold · options'])
    keys(BACK)
    time.sleep(0.45)
    keys(UP, RIGHT, RIGHT, RIGHT, OK)
    expect('downloads', 'Add torrent file', present=['Browse the web'])
    keys(BACK)
    time.sleep(0.45)
    keys(UP, RIGHT, RIGHT, RIGHT, RIGHT, RIGHT)
    expect('voice shortcut', 'Speak')
    keys(RIGHT)
    expect('header', 'Settings')
    keys(OK)
    expect('settings', 'GOSTEX assistant', present=['Home sections', 'System', 'Updates'])
    keys(DOWN, DOWN, DOWN, RIGHT, OK)
    expect('system', 'Initial setup')
    keys(OK)
    picker_hint = ('No folder picker on this TV. You can use GOSTEX storage.' if no_picker else
                   'Open or create a folder on the drive, then choose “Use this folder”.')
    expect('first setup', 'Choose download folder', present=['Torrent engine for downloads', picker_hint])
    if no_picker:
        keys(OK)
        expect('private storage asks before use', 'CANCEL', present=['USE STORAGE', 'GOSTEX storage'])
        keys(BACK)
        expect('private storage cancelled', 'Choose download folder', present=[picker_hint])
    keys(BACK)
    expect('parent', 'Initial setup')
    keys(BACK)
    expect('return from system', 'System')
    keys(UP, UP, UP, OK)
    expect('assistant', 'Speak', present=['Type', 'What’s downloading?', 'What’s playing?', 'Connect AI'])
    keys(DOWN, DOWN, OK)
    expect('connection methods', 'Subscription or key in Pi', present=['Direct OpenAI API'])
    keys(DOWN)
    expect('optional sign-in', 'Direct OpenAI API', present=['Subscription or key in Pi'])
    keys(OK)
    expect('direct setup', 'Enter API key', present=['platform.openai.com/api-keys'])
    # Exercise focus only. Never enter, submit or log credentials.
    keys(OK)
    expect('empty key editor', 'OpenAI API key', present=['Verify and save', 'Cancel'])
    expect_keyboard(True)
    keys(BACK)
    expect('back selects cancel', 'Cancel')
    expect_keyboard(False)
    keys(UP, UP)
    expect('return to key field', 'OpenAI API key')
    expect_keyboard(True)
    keys(BACK)
    expect('cancel after editing', 'Cancel')
    expect_keyboard(False)
    keys(OK)
    expect('return from key editor', 'Enter API key')
    keys(BACK)
    time.sleep(0.3)
    keys(UP, OK)
    expect('Pi installer', 'Install Termux', present=['F-Droid · 0.118.3 · 114 MB', 'QR code and guide'],
           absent=['github.com/termux/termux-app#installation'])
    keys(DOWN, OK)
    expect('Pi guide', 'QR code and guide', present=['github.com/termux/termux-app#installation', 'Open guide on TV'])
    keys(UP)
    expect('back to Pi installer', 'Install Termux')
    keys(BACK)
    expect('return from Pi guide', 'Subscription or key in Pi')
    keys(BACK)
    expect('return from sign-in', 'Connect AI')
    keys(BACK)
    expect('return from assistant', 'GOSTEX assistant')
    keys(BACK)
    expect('close settings', 'Settings', present=['HOME'])

    if args.languages:
        # A language change recreates the activity with the drawer still open.
        # A fresh Home feed must leave focus on the gear when the drawer closes.
        def device_locale():
            return (adb('shell', 'getprop', 'persist.sys.locale'),
                    adb('shell', 'settings', 'get', 'system', 'system_locales'))

        original = device_locale()
        previous = 'English'
        for steps, language, marker, parent, group, settings, home in [
            ((UP,), 'Русский', 'Текущий язык', 'Язык интерфейса', 'Язык и часы', 'Настройки', 'ГЛАВНАЯ'),
            ((DOWN, DOWN), 'Español', 'Idioma actual', 'Idioma de la interfaz', 'Idioma y relojes', 'Ajustes', 'INICIO'),
            ((UP,), 'English', 'Current language', 'Interface language', 'Language & clocks', 'Settings', 'HOME'),
        ]:
            keys(OK)
            # Recreating the app can make opening the first dialog slower.
            # Check the initial focus before sending any directional keys.
            assistant = {'English': 'GOSTEX assistant', 'Русский': 'Помощник GOSTEX',
                         'Español': 'Asistente de GOSTEX'}[previous]
            expect(f'{previous} drawer', assistant)
            keys(DOWN, DOWN, DOWN)
            expected_group = {'English': 'Language & clocks', 'Русский': 'Язык и часы',
                              'Español': 'Idioma y relojes'}[previous]
            expect(f'{previous} locale group', expected_group)
            keys(OK, OK)
            expect(f'current language {previous}', previous)
            keys(*steps, OK)
            time.sleep(1.2)
            expect(f'changed to {language}', language, present=[marker])
            keys(BACK)
            expect(f'{language} summary', parent, present=[language])
            keys(BACK)
            expect(f'{language} group', group)
            keys(BACK)
            expect(f'{language} return to gear', settings, present=[home])
            if device_locale() != original:
                raise RuntimeError('Android locale changed')
            previous = language


if __name__ == '__main__':
    main()
