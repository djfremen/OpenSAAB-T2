# SPDX-License-Identifier: MPL-2.0
"""Android-reference Linux workspace using the shared interface contract."""
import fcntl
import io
import json
from pathlib import Path
from program_identity import display
import queue
import subprocess
import threading
import time
import webbrowser
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from PIL import Image, ImageTk
from shell_core import EmulatorSession, FirmwareStore
import security_status


class Shell:
    def __init__(self, app, state):
        self.app, self.state = Path(app), Path(state)
        self.state.mkdir(parents=True, exist_ok=True)
        self.instance = (self.state / 'app.lock').open('a')
        try:
            fcntl.flock(self.instance, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            self.instance.close()
            raise RuntimeError('OpenSAAB is already running. Return to its existing window.')
        self.spec = json.loads((self.app / 'interface-contract.json').read_text())
        self.colors = self.spec['layout']['colors']
        self.labels = self.spec['labels']
        self.codes = self.spec['key_encoders']
        self.store = FirmwareStore(state, self.app / 'firmware-catalog.json')
        self.root = tk.Tk(className='OpenSAAB')
        self.program_name = display(self.app)
        self.root.title(self.program_name)
        self.root.configure(bg=self.colors['background'])
        self.root.geometry('1060x740')
        self.root.minsize(480, 560)
        self.root.protocol('WM_DELETE_WINDOW', self.close)
        self.events = queue.Queue()
        self.session = None
        self.last_console = ''
        self.busy = False
        self.closed = False
        self.cancel = threading.Event()
        self.expanded = False
        self.layout_mode = None
        self.image = None
        self.photo = None
        self.console_widget = None
        self.firmware_window = None
        self.security_poll=0
        self.security_view=security_status.evaluate(None)
        self.status = tk.StringVar(value='Ready — connect an adapter or explore offline')
        self.vehicle = tk.StringVar(value='Connect an adapter to identify your vehicle')
        self.selection = tk.StringVar()
        self.download_status = tk.StringVar()
        self.root.rowconfigure(0, weight=1)
        self.root.columnconfigure(0, weight=1)
        self.body = self.panel(self.root)
        self.body.grid(row=0, column=0, sticky='nsew', padx=8, pady=8)
        self.button(self.root, self.spec['branding']['support']['button'], self.project_support).grid(row=1, column=0, sticky='ew', padx=8, pady=(0,8))
        # Scrollable header in compact windows; firmware controls never scroll away.
        self.rail_view = tk.Canvas(self.body, width=232, bg=self.colors['background'], highlightthickness=0)
        self.rail_scroll = ttk.Scrollbar(self.body, orient='vertical', command=self.rail_view.yview)
        self.rail_view.configure(yscrollcommand=self.rail_scroll.set)
        self.rail = self.panel(self.rail_view)
        self.rail_item = self.rail_view.create_window(0, 0, anchor='nw', window=self.rail)
        self.rail.bind('<Configure>', lambda e: self.rail_view.configure(scrollregion=self.rail_view.bbox('all')))
        self.rail_view.bind('<Configure>', lambda e: self.rail_view.itemconfigure(self.rail_item, width=e.width))
        header = self.panel(self.rail)
        header.pack(fill='x', pady=(0, 8))
        self.brand_photo = ImageTk.PhotoImage(Image.open(self.app / 'opensaab.png').convert('RGBA').resize((48, 48), Image.Resampling.LANCZOS))
        tk.Label(header, image=self.brand_photo, bg=self.colors['background']).pack(side='left', padx=(0, 6))
        self.root.iconphoto(True, self.brand_photo)
        self.label(header, self.program_name, size=15).pack(side='left', fill='x', expand=True)
        self.button(header, '⋮', self.app_menu).pack(side='right')
        self.label(self.rail, variable=self.vehicle, wrap=228).pack(fill='x', pady=8)
        self.label(self.rail, variable=self.status, wrap=228).pack(fill='x', pady=8)
        self.security_button=self.button(self.rail, 'Security: [N/A]', self.security_details)
        self.security_button.pack(fill='x',pady=4)
        self.session_mode = tk.StringVar(value='read_only')
        self.label(self.rail, self.labels['session_mode'], size=13).pack(fill='x', pady=(6,0))
        self.mode_choices = []
        for key, text in [('read_only', self.labels['session_read_only']), ('full', self.labels['session_full'])]:
            option = tk.Radiobutton(self.rail, text=text, variable=self.session_mode, value=key, anchor='w', bg=self.colors['background'], fg=self.colors['foreground'], selectcolor=self.colors['background'], activebackground=self.colors['background'], activeforeground=self.colors['foreground'], command=self.select_session_mode)
            option.pack(fill='x');self.mode_choices.append(option)
        self.connect = self.button(self.rail, self.labels['connect'], self.connect_adapter, primary=True)
        self.connect.pack(fill='x', pady=4)
        self.offline = self.button(self.rail, self.labels['offline'], self.start)
        self.offline.pack(fill='x', pady=4)
        self.label(self.rail, variable=self.selection, size=11, wrap=228).pack(fill='x', pady=8)
        self.firmware_button = self.button(self.rail, self.labels['firmware'], self.firmware_dialog)
        self.firmware_button.pack(fill='x', pady=4)
        self.label(self.rail, 'Offline mode does not connect to a vehicle.', size=11, wrap=228).pack(fill='x', pady=8)
        self.main = self.panel(self.body)
        self.main.columnconfigure(0, weight=1)
        self.main.rowconfigure(0, weight=1)
        self.lcd = tk.Canvas(self.main, bg='#080f17', highlightthickness=0, takefocus=True)
        self.lcd.grid(row=0, column=0, sticky='nsew')
        self.lcd.bind('<Configure>', lambda e: self.draw())
        self.lcd.bind('<ButtonPress-1>', self.press)
        self.lcd.bind('<ButtonRelease-1>', self.release)
        self.lcd.bind('<Button-4>', lambda e: self.key('UP'))
        self.lcd.bind('<Button-5>', lambda e: self.key('DOWN'))
        self.lcd.bind('<MouseWheel>', lambda e: self.key('UP' if e.delta > 0 else 'DOWN'))
        self.row(self.main, [(k, lambda k=k: self.key(k)) for k in ('S1', 'S2', 'S3', 'S4')]).grid(row=1, sticky='ew', pady=(8, 0))
        self.label(self.main, 'Scroll / swipe ↑ ↓ · Hold for ENTER · EXIT goes back', size=11).grid(row=2, sticky='ew', pady=4)
        self.row(self.main, [('EXIT', lambda: self.key('EXIT')), ('Keypad', self.keypad), ('Actions', self.actions)]).grid(row=3, sticky='ew')
        for event, key in [('Return', 'ENTER'), ('Escape', 'EXIT'), ('Up', 'UP'), ('Down', 'DOWN'), ('Left', 'LEFT'), ('Right', 'RIGHT')]:
            self.root.bind('<' + event + '>', lambda e, key=key: self.key(key))
        self.root.bind('<Configure>', lambda e: self.arrange() if e.widget == self.root else None)
        self.refresh()
        self.root.after(100, self.tick)

    def panel(self, parent):
        return tk.Frame(parent, bg=self.colors['background'])

    def label(self, parent, text='', variable=None, size=13, wrap=0):
        return tk.Label(parent, text=text, textvariable=variable, bg=self.colors['background'],
                        fg=self.colors['foreground'], font=('Sans', size), anchor='w', justify='left', wraplength=wrap)

    def button(self, parent, text, command, primary=False):
        return tk.Button(parent, text=text, command=command, font=('Sans', 13), takefocus=True, wraplength=210,
                         bg=self.colors['primary_button' if primary else 'button'], fg=self.colors['foreground'],
                         activebackground=self.colors['primary_button'], activeforeground=self.colors['foreground'],
                         disabledforeground='#7f8b99', relief='flat', borderwidth=1, highlightthickness=1,
                         highlightbackground=self.colors['border'], padx=8, pady=13)

    def row(self, parent, actions):
        row = self.panel(parent)
        for index, (title, action) in enumerate(actions):
            row.columnconfigure(index, weight=1, uniform='buttons')
            self.button(row, title, action).grid(row=0, column=index, sticky='ew', padx=(0 if index == 0 else 8, 0))
        return row

    def arrange(self):
        width, height = self.root.winfo_width(), self.root.winfo_height()
        wide = width >= self.spec['layout']['wide']['minimum_width_dp'] and width > height
        mode = 'expanded' if self.expanded else 'wide' if wide else 'compact'
        if mode == self.layout_mode:
            return
        self.layout_mode = mode
        for widget in (self.rail_view, self.rail_scroll, self.main):
            widget.grid_forget()
        for i in range(3):
            self.body.columnconfigure(i, weight=0, minsize=0)
            self.body.rowconfigure(i, weight=0, minsize=0)
        if mode == 'wide':
            self.body.columnconfigure(0, minsize=232)
            self.body.columnconfigure(2, weight=1)
            self.body.rowconfigure(0, weight=1)
            self.rail_view.grid(row=0, column=0, sticky='nsew')
            self.rail_scroll.grid(row=0, column=1, sticky='ns')
            self.main.grid(row=0, column=2, sticky='nsew', padx=(8, 0))
        elif mode == 'compact':
            self.body.columnconfigure(0, weight=1)
            self.body.rowconfigure(0, minsize=210)
            self.body.rowconfigure(1, weight=1)
            self.rail_view.grid(row=0, column=0, sticky='nsew')
            self.rail_scroll.grid(row=0, column=1, sticky='ns')
            self.main.grid(row=1, column=0, columnspan=2, sticky='nsew', pady=(8, 0))
        else:
            self.body.rowconfigure(0, weight=1)
            self.body.columnconfigure(0, weight=1)
            self.main.grid(row=0, column=0, sticky='nsew')

    def draw(self):
        self.lcd.delete('all')
        w, h = self.lcd.winfo_width(), self.lcd.winfo_height()
        if self.image is None:
            self.lcd.create_text(w // 2, h // 2, text='Your Tech 2 screen appears here', fill='#99b0c5')
            return
        scale = min(w / 320, h / 240)
        size = (max(1, int(320 * scale)), max(1, int(240 * scale)))
        self.photo = ImageTk.PhotoImage(self.image.resize(size, Image.Resampling.NEAREST))
        self.lcd.create_image(w // 2, h // 2, image=self.photo)

    def press(self, event):
        self.lcd.focus_set()
        self.gesture = (event.y, time.monotonic())

    def release(self, event):
        if not hasattr(self, 'gesture'):
            return
        y, started = self.gesture
        if abs(event.y - y) > 25:
            self.key('UP' if event.y < y else 'DOWN')
        elif time.monotonic() - started >= .45:
            self.key('ENTER')

    def key(self, name):
        if self.session and not self.busy:
            self.session.key(self.codes[name])

    def refresh(self):
        for option in self.mode_choices:
            option.configure(state='disabled' if self.busy or self.session else 'normal')
        entry = self.store.selected
        self.selection.set((entry['label'] if entry else 'Choose a firmware language') + '\nApp interface: English')
        for b in (self.connect, self.offline, self.firmware_button):
            b.configure(state='disabled' if self.busy or self.session else 'normal')

    def worker(self, work, done):
        self.busy = True
        self.refresh()
        def run():
            try:
                result, error = work(), None
            except Exception as e:
                result, error = None, str(e)
            self.events.put((done, result, error))
        threading.Thread(target=run, daemon=True).start()

    def completed(self, result, error):
        if error:
            self.status.set(error)
            messagebox.showerror('OpenSAAB T2', error, parent=self.root)

    def start(self):
        if self.busy or self.session:
            return
        self.status.set('Starting emulation · Offline · No vehicle connection')
        def done(session, error):
            self.session = session
            self.image = None
            self.draw()
            if error:
                self.completed(None, error)
            else:
                self.vehicle.set('Offline exploration · No vehicle connected')
                self.status.set('Emulation mode · Offline · No vehicle connection')
            self.refresh()
        self.worker(lambda: EmulatorSession(self.app / 'tech2-emu', self.store), done)

    def stop(self, after=None):
        if self.busy:
            return
        if not self.session:
            if after:
                after()
            return
        session = self.session
        self.session = None
        self.status.set('Stopping emulation…')
        def done(result, error):
            self.last_console = session.text()
            self.status.set(error or 'Stopped · Ready to start again')
            self.refresh()
            if after and not error:
                after()
        self.worker(session.stop, done)

    def close(self):
        if self.busy:
            self.cancel.set()
            self.status.set('Finishing current operation; close again when ready.')
            return
        def destroy():
            self.closed = True
            self.root.destroy()
        self.stop(destroy)

    def tick(self):
        if time.monotonic()-self.security_poll>=1: self.update_security()
        try:
            while True:
                callback, result, error = self.events.get_nowait()
                self.busy = False
                callback(result, error)
                if self.closed:
                    return
                self.refresh()
        except queue.Empty:
            pass
        if self.session:
            try:
                self.session.pump()
                frame = self.session.frame()
                if frame:
                    self.image = Image.open(io.BytesIO(frame)).copy()
                    self.draw()
            except (OSError, ValueError):
                pass  # A frame being replaced is retried on the next tick.
            if not self.session.running:
                code = self.session.process.returncode
                self.last_console = self.session.text()
                self.session = None
                self.status.set('Session finished' if code == 0 else f'Emulator exited ({code}); see Console.')
                self.refresh()
        if self.console_widget and self.console_widget.winfo_exists():
            text = self.session.text() if self.session else self.last_console
            if text != getattr(self, 'shown_console', None):
                self.shown_console = text
                self.console_widget.configure(state='normal')
                self.console_widget.delete('1.0', 'end')
                self.console_widget.insert('end', text)
                self.console_widget.configure(state='disabled')
                self.console_widget.see('end')
        self.root.after(100, self.tick)

    def dialog(self, title):
        window = tk.Toplevel(self.root)
        window.title(title)
        window.configure(bg=self.colors['background'])
        window.transient(self.root)
        window.attributes('-type', 'dialog')
        def present():
            window.update_idletasks()
            width, height = window.winfo_width(), window.winfo_height()
            x = self.root.winfo_rootx() + (self.root.winfo_width() - width) // 2
            y = self.root.winfo_rooty() + (self.root.winfo_height() - height) // 2
            x = max(8, min(x, window.winfo_screenwidth() - width - 8))
            y = max(48, min(y, window.winfo_screenheight() - height - 8))
            window.geometry(f'+{x}+{y}')
            window.lift()
            window.focus_set()
        window.after_idle(present)
        return window

    def popup(self, title, items):
        menu = self.dialog(title)
        for label, action in items:
            self.button(menu, label, lambda action=action: (menu.destroy(), action())).pack(fill='x', padx=12, pady=4)
        self.button(menu, 'Close', menu.destroy).pack(fill='x', padx=12, pady=8)

    def unavailable(self, action):
        messagebox.showinfo(action, 'This Linux preview does not yet support this operation. No adapter command was sent. Offline firmware menus remain available.', parent=self.root)

    def select_session_mode(self):
        if self.busy or self.session:
            return
        label = self.labels['session_full' if self.session_mode.get() == 'full' else 'session_read_only']
        self.status.set('Session Mode: ' + label + ' · Ready')

    def connect_adapter(self):
        mode = self.labels['session_full' if self.session_mode.get() == 'full' else 'session_read_only']
        messagebox.showinfo('Session Mode: ' + mode, mode + ' vehicle sessions are unavailable in this Linux preview. No adapter command was sent. Offline firmware menus remain available.', parent=self.root)

    def update_security(self):
        self.security_poll=time.monotonic()
        entry=self.store.selected
        card=self.store.card(entry) if entry else None
        try:
            if self.session: card=self.session.run/'card.bin'
            else:
                meta=json.loads((self.state/'latest-session.json').read_text())
                run=Path(meta['run']).resolve()
                if entry and meta.get('firmware')==entry['id'] and run.parent==(self.state/'runs').resolve():card=run/'card.bin'
        except (OSError,KeyError,ValueError):pass
        receipt=card.parent/'security-processing-status.properties' if card else self.state/'security-processing-status.properties'
        if not receipt.exists():receipt=self.state/'security-processing-status.properties'
        self.security_view=security_status.read(card,receipt)
        self.security_button.configure(text=self.security_view['summary'],fg=self.security_view['color'])

    def security_details(self):
        self.update_security()
        messagebox.showinfo('Vehicle and security status',self.security_view['details']+'\n\nLast connection · Date unknown\nDesktop security processing is not yet integrated.',parent=self.root)

    def actions(self):
        names = ['Get security access', 'Read engine codes — HS-CAN', 'Read DTC', 'Clear DTC', 'Engine Data', 'Saved DTC reports']
        self.popup('Actions', [(n, lambda n=n: self.unavailable(n)) for n in names] + [
            ('Vehicle and security status',self.security_details), (self.labels['restore' if self.expanded else 'expand'], self.expand), ('App menu', self.app_menu)])

    def expand(self):
        self.expanded = not self.expanded
        self.arrange()

    def app_menu(self):
        items = [('Stop emulation', self.stop)] if self.session else []
        items += [('Run without an adapter', self.start), ('Firmware selection', self.firmware_dialog),
                  ('Adapter & advanced tools', self.connect_adapter), ('Report issue', self.report_issue),
                  ('Console', self.console), ('Check for updates', lambda: self.unavailable('Check for updates')),
                  ('About / Support', self.project_support), ('Firmware controls help', self.help)]
        self.popup('App menu', items)

    def help(self):
        messagebox.showinfo('Firmware controls', 'Scroll or swipe ↑ / ↓ to move one item. Hold for ENTER. EXIT returns inside firmware; it does not stop emulation. Keypad contains all firmware keys.', parent=self.root)

    def project_support(self):
        s = self.spec['branding']['support']
        if self.busy or self.session:
            messagebox.showinfo('Support OpenSAAB', s['wait'], parent=self.root)
            return
        window = self.dialog(s['title'])
        self.label(window, s['message'] + '\n\n' + s['external'] + '\nKo-fi: ' + s['url'] + '\n\n' + s['community_message'], wrap=420).pack(padx=16, pady=16)
        def launch(key, approved):
            if s[key] != approved:
                return
            try:
                if not webbrowser.open(s[key]):
                    raise RuntimeError(s['no_browser'])
                window.destroy()
            except Exception:
                messagebox.showerror(s['title'], s['no_browser'], parent=window)
        self.button(window, s['donate'], lambda: launch('url', 'https://ko-fi.com/djfremen')).pack(fill='x', padx=16, pady=4)
        self.button(window, s['community_label'], lambda: launch('community_url', 'https://discord.gg/FxnFe8vQht')).pack(fill='x', padx=16, pady=4)
        self.button(window, s['close'], window.destroy).pack(fill='x', padx=16, pady=4)

    def about(self):
        messagebox.showinfo('OpenSAAB T2', self.program_name+'\nAndroid-reference workspace and diagnostic-language selection.\n\nOffline only. Linux Chipsoft VIN/DTC, advanced actions and in-app updates remain incomplete. App controls currently use English.', parent=self.root)

    def report_issue(self):
        messagebox.showinfo('Report issue', 'Session logs are saved locally at:\n' + str(self.state / 'runs') + '\n\nOnline report submission is not yet integrated. Review private information before sharing a log.', parent=self.root)

    def console(self):
        window = self.dialog('Console')
        self.console_widget = tk.Text(window, bg='#080f17', fg=self.colors['foreground'], width=90, height=28, wrap='word')
        self.console_widget.pack(fill='both', expand=True)
        self.shown_console = None
        self.button(window, 'Close', window.destroy).pack(fill='x')

    def keypad(self):
        window = self.dialog('Firmware keypad')
        window.geometry('360x540')
        rows = [('HELP', 'UP', 'YES'), ('LEFT', 'ENTER', 'RIGHT'), ('DOWN', 'NO', 'EXIT'),
                ('F0', 'F1', 'F2'), ('F3', 'F4', 'F5'), ('F6', 'F7', 'F8'),
                ('F9', 'S1', 'S2'), ('S3', 'S4')]
        arrows = dict(UP='↑', DOWN='↓', LEFT='←', RIGHT='→')
        for row in rows:
            self.row(window, [(arrows.get(k, k), lambda k=k: self.key(k) if k else None) for k in row]).pack(fill='x', padx=8, pady=4)
        self.button(window, 'Close', window.destroy).pack(fill='x', padx=8, pady=8)

    def firmware_dialog(self):
        if self.busy or self.session:
            self.status.set('Stop emulation before changing firmware.')
            return
        if self.firmware_window and self.firmware_window.winfo_exists():
            self.firmware_window.lift()
            return
        window = self.firmware_window = self.dialog('Firmware selection')
        window.geometry('640x540')
        window.minsize(600, 520)
        self.label(window, 'Choose diagnostic language', size=18).pack(anchor='w', padx=16, pady=12)
        self.label(window, 'App controls currently use English. Your working firmware is preserved.', size=11).pack(anchor='w', padx=16)
        choices = ttk.Combobox(window, values=[e['label'] for e in self.store.entries], state='readonly')
        choices.pack(fill='x', padx=16, pady=16)
        choices.current(next((i for i,e in enumerate(self.store.entries) if e['id'] == self.store.selected_id), 0))
        self.download_status.set('Ready')
        self.label(window, variable=self.download_status, wrap=580).pack(fill='x', padx=16, pady=8)
        def done(result, error):
            self.download_status.set(error or 'Verified and selected. Ready to start.')
            choices.configure(state='readonly')
            download.configure(state='normal')
            use.configure(state='normal')
            self.refresh()
        def begin(download_it):
            if self.busy:
                return
            entry = self.store.entries[choices.current()]
            self.cancel.clear()
            choices.configure(state='disabled')
            download.configure(state='disabled')
            use.configure(state='disabled')
            self.download_status.set('Downloading and verifying…' if download_it else 'Verifying saved firmware…')
            def work():
                if download_it:
                    self.store.download(entry, self.cancel, lambda n,total: None)
                else:
                    self.store.activate(entry)
            self.worker(work, done)
        download = self.button(window, 'Download and use', lambda: begin(True), primary=True)
        download.pack(fill='x', padx=16, pady=4)
        use = self.button(window, 'Use downloaded image', lambda: begin(False))
        use.pack(fill='x', padx=16, pady=4)
        def import_runtime():
            if self.busy:
                return
            folder = filedialog.askdirectory(parent=window, title='Import existing runtime folder')
            if folder:
                self.worker(lambda: self.store.import_runtime(folder), done)
        self.button(window, 'Import runtime folder', import_runtime).pack(fill='x', padx=16, pady=4)
        def close():
            if self.busy:
                self.cancel.set()
                self.download_status.set('Cancelling; previous selection will be retained…')
            else:
                window.destroy()
        self.button(window, 'Cancel / Close', close).pack(fill='x', padx=16, pady=8)
        window.protocol('WM_DELETE_WINDOW', close)

    def run(self):
        self.root.mainloop()


def run(app, state):
    Shell(app, state).run()
