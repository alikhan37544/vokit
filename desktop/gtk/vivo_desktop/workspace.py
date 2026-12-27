"""Per-app Android workspace windows backed by the ADB shell helper."""
import base64
import collections
import json
import os
import socket
import subprocess
import threading
import time

import gi

gi.require_version('Gtk', '4.0')
gi.require_version('Adw', '1')
gi.require_version('Gst', '1.0')
from gi.repository import Adw, Gdk, GLib, Gst, Gtk, Pango

from .media import (
    KEY_CODES, FramedRecords, SURFACE_SCROLL_PIXELS, VideoPipeline,
    _push, pinch_points, picture_point, scroll_ticks,
)


class WorkspaceService:
    """Owns one `vivolinux workspace serve` daemon for this desktop session."""

    def __init__(self, cli_path, socket_path):
        self.cli_path = cli_path
        self.socket_path = socket_path
        self.process = None
        self.lock = threading.Lock()
        self.audio_lock = threading.Lock()
        self.audio = None
        self.audio_users = 0
        self.start()

    def start(self):
        try:
            os.unlink(self.socket_path)
        except FileNotFoundError:
            pass
        self.process = subprocess.Popen(
            [self.cli_path, 'workspace', 'serve', '--socket', self.socket_path],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        deadline = time.monotonic() + 15
        last_error = None
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                raise RuntimeError('Workspace helper could not connect to the phone. Connect the phone with ADB enabled.')
            try:
                self.call({'op': 'ping'}, timeout=1.0)
                return
            except (OSError, ValueError, RuntimeError) as error:
                last_error = error
                time.sleep(0.2)
        raise RuntimeError(str(last_error) if last_error else 'Workspace helper did not start.')

    def alive(self):
        return self.process is not None and self.process.poll() is None

    def reconnect_adb(self):
        try:
            self.call({'op': 'reconnect'}, timeout=3.0)
        except (OSError, ValueError, RuntimeError):
            pass

    def call(self, request, timeout=15.0):
        data = json.dumps(request, separators=(',', ':')).encode() + b'\n'
        sock = socket.socket(socket.AF_UNIX)
        sock.settimeout(timeout)
        try:
            sock.connect(self.socket_path)
            sock.sendall(data)
            result = bytearray()
            while b'\n' not in result:
                chunk = sock.recv(65536)
                if not chunk:
                    break
                result.extend(chunk)
                if len(result) > 8 * 1024 * 1024:
                    raise RuntimeError('Workspace response was too large.')
            if not result:
                raise RuntimeError('Workspace helper closed the connection.')
            response = json.loads(bytes(result).split(b'\n', 1)[0])
            if not isinstance(response, dict):
                raise RuntimeError('Invalid workspace response.')
            if not response.get('ok'):
                raise RuntimeError(str(response.get('error', 'Workspace action failed.'))[:240])
            return response
        finally:
            sock.close()

    def acquire_audio(self):
        with self.audio_lock:
            self.audio_users += 1
            if self.audio_users == 1:
                try:
                    self.audio = WorkspaceAudioPlayer(self.socket_path)
                except (GLib.Error, RuntimeError, OSError):
                    self.audio = None

    def release_audio(self):
        audio = None
        with self.audio_lock:
            self.audio_users = max(0, self.audio_users - 1)
            if self.audio_users == 0 and self.audio is not None:
                audio, self.audio = self.audio, None
        if audio is not None:
            audio.close()

    def close(self):
        with self.audio_lock:
            audio, self.audio = self.audio, None
            self.audio_users = 0
        if audio is not None:
            audio.close()
        process, self.process = self.process, None
        if process and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=1)
        try:
            os.unlink(self.socket_path)
        except FileNotFoundError:
            pass


class WorkspaceAudioPlayer:
    """Single shared desktop audio sink for workspace playback."""

    def __init__(self, socket_path):
        self.socket_path = socket_path
        self.closed = threading.Event()
        self.sock = None
        self.pipeline = Gst.parse_launch(
            'appsrc name=source ! queue max-size-buffers=4 leaky=downstream ! '
            'audioconvert ! audioresample ! autoaudiosink sync=false'
        )
        self.source = self.pipeline.get_by_name('source')
        self.source.set_property('caps', Gst.Caps.from_string(
            'audio/x-raw,format=S16LE,layout=interleaved,rate=48000,channels=2'))
        self.source.set_property('is-live', True)
        self.source.set_property('do-timestamp', True)
        self.source.set_property('format', Gst.Format.TIME)
        self.pipeline.set_state(Gst.State.PLAYING)
        self.thread = threading.Thread(target=self._run, daemon=True, name='vokit-workspace-audio')
        self.thread.start()

    def _run(self):
        try:
            sock = socket.socket(socket.AF_UNIX)
            self.sock = sock
            sock.settimeout(3)
            sock.connect(self.socket_path)
            sock.sendall(b'{"op":"audio"}\n')
            sock.settimeout(0.05)
            parser = FramedRecords()
            while not self.closed.is_set():
                try:
                    data = sock.recv(65536)
                except socket.timeout:
                    continue
                if not data:
                    break
                for kind, body in parser.feed(data):
                    if kind == 5:
                        try:
                            _push(self.source, body)
                        except (RuntimeError, GLib.Error):
                            return
        except (OSError, ValueError, RuntimeError, GLib.Error):
            pass
        finally:
            self.closed.set()
            if self.sock:
                try:
                    self.sock.close()
                except OSError:
                    pass

    def close(self):
        self.closed.set()
        if self.sock:
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        try:
            self.pipeline.set_state(Gst.State.NULL)
        except Exception:
            pass


class WorkspaceStream:
    """One virtual-display video/input stream connected to the workspace daemon."""

    def __init__(self, socket_path, display_id, decoder, on_live, on_error):
        self.socket_path = socket_path
        self.display_id = display_id
        self.decoder = decoder
        self.on_live = on_live
        self.on_error = on_error
        self.closed = threading.Event()
        self.lock = threading.Lock()
        self.outgoing = collections.deque()
        self.sock = None
        self.thread = None
        self.error = None

    def start(self):
        self.thread = threading.Thread(target=self._run, daemon=True, name='vokit-workspace-stream')
        self.thread.start()

    def send(self, event):
        if self.closed.is_set():
            return
        data = json.dumps(event, ensure_ascii=False, separators=(',', ':')).encode() + b'\n'
        if len(data) > 8192:
            return
        with self.lock:
            if len(self.outgoing) < 128:
                self.outgoing.append(data)

    def _run(self):
        try:
            sock = socket.socket(socket.AF_UNIX)
            self.sock = sock
            sock.settimeout(3)
            sock.connect(self.socket_path)
            sock.sendall((json.dumps({'op': 'stream', 'displayId': self.display_id}, separators=(',', ':')) + '\n').encode())
            sock.settimeout(0.05)
            parser = FramedRecords()
            last_data = time.monotonic()
            live = False
            while not self.closed.is_set():
                with self.lock:
                    outgoing = list(self.outgoing)
                    self.outgoing.clear()
                for line in outgoing:
                    sock.sendall(line)
                try:
                    data = sock.recv(65536)
                except socket.timeout:
                    if time.monotonic() - last_data > 60:
                        raise RuntimeError('Workspace video timed out.')
                    continue
                if not data:
                    break
                last_data = time.monotonic()
                for kind, body in parser.feed(data):
                    if kind == 2:
                        self.decoder.push(body)
                        if not live:
                            live = True
                            self.on_live()
                    elif kind == 1:
                        try:
                            info = json.loads(body)
                        except ValueError:
                            continue
                        if isinstance(info, dict) and info.get('error'):
                            raise RuntimeError(str(info['error'])[:240])
                    elif kind == 3:
                        try:
                            info = json.loads(body)
                        except ValueError:
                            info = {}
                        if isinstance(info, dict) and info.get('error'):
                            raise RuntimeError(str(info['error'])[:240])
            if not self.closed.is_set():
                self.on_error('Workspace video disconnected.')
        except (OSError, ValueError, RuntimeError, GLib.Error) as error:
            if not self.closed.is_set():
                self.error = str(error)
                self.on_error(str(error)[:240] if isinstance(error, (ValueError, RuntimeError)) else 'Workspace stream unavailable.')
        finally:
            self.closed.set()
            if self.sock:
                try:
                    self.sock.close()
                except OSError:
                    pass

    def stop(self):
        self.closed.set()
        if self.sock:
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


class WorkspacePicture(Gtk.Picture):
    """Give the stream a sane default size without forcing a minimum size."""

    def do_measure(self, orientation, for_size):
        if orientation == Gtk.Orientation.HORIZONTAL:
            return 160, 900, -1, -1
        return 120, 700, -1, -1


class WorkspaceAppWindow(Adw.Window):
    """One Android app running on its own resizable virtual display."""

    def __init__(self, app, service, app_info, on_closed=None, mode='app'):
        title_text = 'Phone mirror' if mode == 'mirror' else 'Desktop mode' if mode == 'desktop' else str(app_info.get('label', 'App'))
        super().__init__(application=app, title=title_text, resizable=True)
        self.app_info = app_info
        self.mode = mode
        self.service = service
        self.on_closed = on_closed
        self.closed = False
        self.display_id = None
        self.decoder = None
        self.session = None
        self.creating = False
        self.retry_source = None
        self.stream_generation = 0
        self.live = False
        self.audio_acquired = False
        self.display_size = (900, 700)
        self.requested_alloc = None
        self.pending_alloc = None
        self.alloc_changed_at = 0.0
        self.resize_busy = False
        self.destroying = False
        self.geom = (720, 1600) if mode == 'mirror' else (1200, 800) if mode == 'desktop' else (900, 700)
        self.pressed = False
        self.point = None
        self.origin = (0.0, 0.0)
        self.hover = None
        self.scroll_remainder = [0.0, 0.0]
        self.pinching = False
        self.pinch = None

        monitor = self.get_display().get_monitor_at_surface(self.get_surface()) if self.get_surface() else None
        bounds = monitor.get_geometry() if monitor else None
        max_width = min(1200, (bounds.width - 120) if bounds else 1000)
        max_height = min(850, (bounds.height - 140) if bounds else 800)
        if mode == 'mirror':
            width = max(360, min(470, max_width))
            height = max(480, min(900, max_height + 50))
            self.set_default_size(width, height)
            self.set_size_request(260, 420)
        elif mode == 'desktop':
            self.set_default_size(max(640, min(1200, max_width)), max(420, min(800, max_height)))
            self.set_size_request(420, 280)
        else:
            self.set_default_size(max(360, min(900, max_width)), max(260, min(700, max_height)))
            self.set_size_request(280, 180)

        toolbar = Adw.ToolbarView()
        header = Adw.HeaderBar()
        header.add_css_class('flat')
        title = Adw.WindowTitle(title=title_text)
        header.set_title_widget(title)
        header.set_decoration_layout(':minimize,close')
        self.desktop_apps_button = None
        if mode == 'desktop':
            self.desktop_apps_button = Gtk.Button(label='Apps')
            self.desktop_apps_button.set_tooltip_text('Open the phone app drawer and launch apps on this desktop')
            self.desktop_apps_button.set_sensitive(False)
            self.desktop_apps_button.connect('clicked', lambda *_: self._show_desktop_apps())
            header.pack_start(self.desktop_apps_button)
        toolbar.add_top_bar(header)

        self.picture = WorkspacePicture()
        self.picture.set_hexpand(True)
        self.picture.set_vexpand(True)
        self.picture.set_can_shrink(True)
        try:
            self.picture.set_content_fit(Gtk.ContentFit.CONTAIN if mode == 'mirror' else Gtk.ContentFit.FILL)
        except (AttributeError, TypeError):
            pass
        self.picture.set_focusable(True)
        self.status = Gtk.Label(label='Starting app…', halign=Gtk.Align.CENTER, valign=Gtk.Align.CENTER)
        self.status.add_css_class('muted')
        self.status.set_margin_start(12)
        self.status.set_margin_end(12)
        overlay = Gtk.Overlay()
        overlay.set_child(self.picture)
        overlay.add_overlay(self.status)
        toolbar.set_content(overlay)
        self.set_content(toolbar)

        self.decoder = VideoPipeline(self.picture, self._set_status)
        self.connect('close-request', self._close_request)
        self._install_input()
        self._size_timer = GLib.timeout_add(120, self._poll_size) if self.mode != 'mirror' else None
        GLib.idle_add(self._begin)

    def _set_status(self, text, error=False):
        def update():
            if self.closed:
                return False
            self.status.set_text(str(text))
            self.status.set_visible(bool(text))
            return False
        try:
            GLib.idle_add(update)
        except Exception:
            pass

    def _begin(self):
        if self.closed or self.destroying or self.creating:
            return False
        if self.retry_source is not None:
            GLib.source_remove(self.retry_source)
            self.retry_source = None
        self.creating = True
        self._set_status('Connecting to phone…' if self.mode == 'mirror' else 'Starting app…')
        if self.mode == 'mirror':
            request = {
                'op': 'create', 'kind': 'mirror',
                'source_display_id': 0,
                'width': self.geom[0], 'height': self.geom[1],
                'dpi': 240, 'fps': 60, 'refresh': 60,
                'name': 'vokit-mirror',
            }
        elif self.mode == 'desktop':
            request = {
                'op': 'create', 'kind': 'desktop',
                'width': self.geom[0], 'height': self.geom[1],
                'dpi': 240, 'fps': 60, 'refresh': 120,
                'name': 'vokit-desktop',
            }
        else:
            request = {
                'op': 'create', 'kind': 'app',
                'package': self.app_info.get('package', ''),
                'activity': self.app_info.get('activity', ''),
                'width': self.geom[0], 'height': self.geom[1],
                'dpi': 240, 'fps': 120, 'refresh': 120,
                'name': 'vokit-app',
            }

        def work():
            try:
                application = self.get_application()
                if hasattr(application, 'ensure_workspace'):
                    service = application.ensure_workspace()
                else:
                    service = self.service
                if service is None:
                    raise RuntimeError('Workspace helper is unavailable.')
                self.service = service
                response = service.call(request, timeout=20.0)
            except (OSError, ValueError, RuntimeError) as error:
                GLib.idle_add(self._begin_failed, str(error))
                return
            GLib.idle_add(self._created, response)
        threading.Thread(target=work, daemon=True, name='vokit-workspace-create').start()
        return False

    def _schedule_retry(self, delay=2.0):
        if self.closed or self.destroying or self.retry_source is not None:
            return
        def retry():
            self.retry_source = None
            if not self.closed and not self.destroying:
                self._begin()
            return False
        self.retry_source = GLib.timeout_add(max(1, int(delay * 1000)), retry)

    def _begin_failed(self, error):
        self.creating = False
        if self.closed:
            return False
        self._set_status(error + ' Retrying when the phone is available…', True)
        self._schedule_retry()
        return False

    def _created(self, response):
        self.creating = False
        if self.closed:
            try:
                self.service.call({'op': 'destroy', 'displayId': response['display_id']}, timeout=5.0)
            except (OSError, ValueError, RuntimeError):
                pass
            return False
        self.display_id = int(response['display_id'])
        self.display_size = (int(response['width']), int(response['height']))
        self.requested_alloc = self.display_size
        if self.desktop_apps_button is not None:
            self.desktop_apps_button.set_sensitive(True)
        if hasattr(self.service, 'acquire_audio') and not self.audio_acquired:
            self.service.acquire_audio()
            self.audio_acquired = True
        self.live = False
        self.stream_generation += 1
        generation = self.stream_generation
        self._set_status('Connecting video…')
        self.session = WorkspaceStream(
            self.service.socket_path, self.display_id, self.decoder,
            lambda: GLib.idle_add(self._stream_live, generation),
            lambda text: GLib.idle_add(self._stream_error, generation, text),
        )
        self.session.start()
        return False

    def retry_now(self):
        if self.closed or self.destroying or self.creating:
            return
        if self.session is not None and not self.session.closed.is_set():
            return
        if self.session is not None:
            self._stream_error(self.stream_generation, 'Workspace video disconnected.')
            return
        if self.retry_source is not None:
            GLib.source_remove(self.retry_source)
            self.retry_source = None
        self._begin()

    def _show_desktop_apps(self):
        if self.display_id is None:
            return
        dialog = Adw.Dialog(title='Phone apps', content_width=720, content_height=600)
        outer = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        for setter in (outer.set_margin_top, outer.set_margin_bottom, outer.set_margin_start, outer.set_margin_end):
            setter(14)
        search = Gtk.SearchEntry(placeholder_text='Search phone apps')
        outer.append(search)
        status = Gtk.Label(label='Loading apps…', xalign=0)
        status.add_css_class('muted')
        outer.append(status)
        scroll = Gtk.ScrolledWindow(vexpand=True, hexpand=True)
        flow = Gtk.FlowBox()
        flow.set_selection_mode(Gtk.SelectionMode.NONE)
        flow.set_max_children_per_line(4)
        flow.set_min_children_per_line(2)
        flow.set_row_spacing(8)
        flow.set_column_spacing(8)
        scroll.set_child(flow)
        outer.append(scroll)
        dialog.set_child(outer)
        state = {'apps': []}

        def close_dialog(*_):
            dialog.close()

        def launch(info):
            if self.display_id is None:
                return
            dialog.close()
            display_id = self.display_id

            def work():
                try:
                    self.service.call({
                        'op': 'launch', 'displayId': display_id,
                        'package': info.get('package', ''),
                        'activity': info.get('activity', ''),
                    }, timeout=10.0)
                except (OSError, ValueError, RuntimeError) as error:
                    GLib.idle_add(self._set_status, str(error), True)
            threading.Thread(target=work, daemon=True, name='vokit-desktop-launch').start()

        def populate(apps):
            while True:
                child = flow.get_first_child()
                if child is None:
                    break
                flow.remove(child)
            for info in apps:
                button = Gtk.Button()
                button.add_css_class('flat')
                content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=5)
                content.set_halign(Gtk.Align.CENTER)
                content.set_valign(Gtk.Align.CENTER)
                content.set_size_request(140, 96)
                image = Gtk.Image(icon_name='application-x-executable-symbolic', pixel_size=40)
                icon = info.get('icon')
                if isinstance(icon, str) and icon:
                    try:
                        texture = Gdk.Texture.new_from_bytes(GLib.Bytes.new(base64.b64decode(icon, validate=True)))
                        image.set_from_paintable(texture)
                        image.set_pixel_size(46)
                    except (ValueError, TypeError, GLib.Error):
                        pass
                content.append(image)
                text = Gtk.Label(label=str(info.get('label', info.get('package', ''))))
                text.set_ellipsize(Pango.EllipsizeMode.END)
                text.set_max_width_chars(17)
                text.set_justify(Gtk.Justification.CENTER)
                content.append(text)
                button.set_child(content)
                button.set_tooltip_text(str(info.get('package', '')))
                button.connect('clicked', lambda _button, current=info: launch(current))
                child = Gtk.FlowBoxChild()
                child.set_child(button)
                flow.append(child)
            flow.show()

        def filter_apps(*_):
            query = search.get_text().strip().lower()
            if not query:
                populate(state['apps'])
                return
            populate([app for app in state['apps']
                      if query in f"{app.get('label', '')} {app.get('package', '')}".lower()])

        def load_apps():
            try:
                response = self.service.call({'op': 'apps'}, timeout=20.0)
                apps = [app for app in response.get('apps', []) if isinstance(app, dict)]
                def loaded():
                    state['apps'] = apps
                    populate(apps)
                    status.set_text(f'{len(apps)} apps available · click one to open it in Desktop mode')
                    return False
                GLib.idle_add(loaded)
            except (OSError, ValueError, RuntimeError) as error:
                GLib.idle_add(status.set_text, str(error)[:240])
        search.connect('search-changed', filter_apps)
        threading.Thread(target=load_apps, daemon=True, name='vokit-desktop-apps').start()
        dialog.present(self)

    def _stream_error(self, generation, text):
        if self.closed or generation != self.stream_generation:
            return False
        self.live = False
        session, self.session = self.session, None
        if session is not None:
            session.stop()
        display_id, self.display_id = self.display_id, None
        if display_id is not None:
            service = self.service
            def destroy():
                try:
                    service.call({'op': 'destroy', 'displayId': display_id}, timeout=5.0)
                except (OSError, ValueError, RuntimeError):
                    pass
            threading.Thread(target=destroy, daemon=True, name='vokit-workspace-destroy').start()
        if self.audio_acquired and hasattr(self.service, 'release_audio'):
            self.service.release_audio()
            self.audio_acquired = False
        self._set_status('Reconnecting to phone…' if not text else f'{text} Retrying…', True)
        self._schedule_retry()
        return False

    def _stream_live(self, generation):
        if self.closed or generation != self.stream_generation:
            return False
        self.live = True
        self._set_status('')
        self.picture.grab_focus()
        return False

    def _size_scale(self):
        surface = self.get_surface()
        try:
            return max(1, int(surface.get_scale()))
        except Exception:
            return 1

    def _poll_size(self):
        if self.closed:
            return False
        if self.mode == 'mirror':
            return True
        if self.display_id is None or self.resize_busy or self.destroying:
            return True
        width, height = self.picture.get_width(), self.picture.get_height()
        if width < 160 or height < 120:
            return True
        scale = self._size_scale()
        candidate = (max(160, min(4096, int(width * scale))), max(120, min(4096, int(height * scale))))
        now = time.monotonic()
        if candidate != self.pending_alloc:
            self.pending_alloc = candidate
            self.alloc_changed_at = now
        elif candidate != self.requested_alloc and now - self.alloc_changed_at > 0.18:
            self._request_resize(*candidate)
        return True

    def _request_resize(self, width, height):
        if self.resize_busy or self.display_id is None or self.closed:
            return
        self.resize_busy = True
        display_id = self.display_id
        def work():
            try:
                response = self.service.call({'op': 'resize', 'displayId': display_id, 'width': width, 'height': height}, timeout=15.0)
                GLib.idle_add(self._resized, width, height, None)
            except (OSError, ValueError, RuntimeError) as error:
                GLib.idle_add(self._resized, width, height, str(error))
        threading.Thread(target=work, daemon=True, name='vokit-workspace-resize').start()

    def _resized(self, width, height, error):
        self.resize_busy = False
        if error:
            self._set_status(error, True)
        else:
            self.requested_alloc = (width, height)
            self.display_size = (width, height)
        return False

    def _position(self, x, y, clamp=False):
        width, height = self.display_size
        return picture_point(x, y, self.picture.get_width(), self.picture.get_height(), width, height, clamp)

    def _send(self, event):
        if self.session and self.display_id is not None:
            self.session.send(event)

    def _touch(self, action, point):
        self._send({'kind': 'touch', 'action': action, 'x': point[0], 'y': point[1], 'pointer': 0})

    def _drag_begin(self, gesture, x, y):
        if self.pinching:
            return
        point = self._position(x, y)
        if point is None:
            return
        self.picture.grab_focus()
        self.origin = (x, y)
        self.point, self.pressed = point, True
        self._touch('down', point)

    def _drag_update(self, gesture, x, y):
        if self.pressed:
            point = self._position(self.origin[0] + x, self.origin[1] + y, True)
            if point:
                self.point = point
                self._touch('move', point)

    def _release(self, *_):
        if self.pinching:
            self._pinch_end()
        if self.pressed and self.point:
            self._touch('up', self.point)
        self.pressed = False

    def _event_point(self, event=None, clamp=False):
        if event is not None:
            ok, x, y = event.get_position()
            if ok:
                self.hover = (x, y)
                point = self._position(x, y, clamp)
                if point:
                    return point
        if self.hover:
            return self._position(*self.hover, clamp)
        return None

    def _scroll(self, controller, dx, dy):
        point = self._event_point(controller.get_current_event())
        if not point:
            return False
        if controller.get_unit() == Gdk.ScrollUnit.SURFACE:
            dx, dy = dx / SURFACE_SCROLL_PIXELS, dy / SURFACE_SCROLL_PIXELS
        for horizontal, vertical in scroll_ticks(dx, dy, self.scroll_remainder):
            self._send({'kind': 'scroll', 'x': point[0], 'y': point[1], 'hscroll': horizontal, 'vscroll': vertical})
        return True

    def _pinch_start(self, x, y):
        point = self._position(x, y, True)
        if point is None:
            return False
        if self.pressed:
            self.pressed = False
            if self.point:
                self._touch('up', self.point)
        self.picture.grab_focus()
        self._send({'kind': 'tap', 'x': point[0], 'y': point[1]})
        return True

    def _pinch_update(self, scale):
        pass

    def _pinch_end(self):
        self.pinching = False

    def _commit(self, context, text):
        text = text.replace('\r', '\n')
        if text and all(ord(char) >= 32 or char == '\n' for char in text) and len(text.encode()) <= 4096:
            self._send({'kind': 'text', 'text': text})

    def _key(self, controller, keyval, keycode, state):
        if keyval == Gdk.KEY_Escape:
            self._navigate(4)
            return True
        if keyval in (Gdk.KEY_Return, Gdk.KEY_KP_Enter):
            self._commit(None, '\n')
            return True
        android_code = KEY_CODES.get(keyval)
        if android_code is not None:
            self._navigate(android_code)
            return True
        return False

    def _navigate(self, code):
        self._send({'kind': 'key', 'action': 'down', 'keycode': code})
        self._send({'kind': 'key', 'action': 'up', 'keycode': code})
        self.picture.grab_focus()

    def _install_input(self):
        drag = Gtk.GestureDrag(button=1)
        drag.connect('drag-begin', self._drag_begin)
        drag.connect('drag-update', self._drag_update)
        drag.connect('drag-end', lambda gesture, x, y: (self._drag_update(gesture, x, y), self._release()))
        drag.connect('cancel', self._release)
        self.picture.add_controller(drag)
        motion = Gtk.EventControllerMotion()
        motion.connect('motion', lambda controller, x, y: setattr(self, 'hover', (x, y)))
        self.picture.add_controller(motion)
        scroll = Gtk.EventControllerScroll(flags=Gtk.EventControllerScrollFlags.BOTH_AXES)
        scroll.connect('scroll', self._scroll)
        self.picture.add_controller(scroll)
        im = Gtk.IMMulticontext()
        im.set_client_widget(self.picture)
        im.connect('commit', self._commit)
        keys = Gtk.EventControllerKey()
        keys.set_im_context(im)
        keys.connect('key-pressed', self._key)
        self.picture.add_controller(keys)
        focus = Gtk.EventControllerFocus()
        focus.connect('enter', lambda *_: im.focus_in())
        focus.connect('leave', lambda *_: (self._release(), im.focus_out()))
        self.picture.add_controller(focus)

    def _close_request(self, *_):
        self.destroying = True
        if self._size_timer:
            GLib.source_remove(self._size_timer)
            self._size_timer = None
        if self.retry_source is not None:
            GLib.source_remove(self.retry_source)
            self.retry_source = None
        self.stream_generation += 1
        self.creating = False
        self.closed = True
        if self.session:
            self.session.stop()
        if self.audio_acquired and hasattr(self.service, 'release_audio'):
            self.service.release_audio()
            self.audio_acquired = False
        if self.decoder:
            self.decoder.close()
        display_id = self.display_id
        self.display_id = None
        if self.on_closed:
            self.on_closed(self)
        if display_id is not None:
            def destroy():
                try:
                    self.service.call({'op': 'destroy', 'displayId': display_id}, timeout=5.0)
                except (OSError, ValueError, RuntimeError):
                    pass
            threading.Thread(target=destroy, daemon=True, name='vokit-workspace-destroy').start()
        return False


class WorkspaceWindow(Adw.Window):
    """App drawer for the workspace; launches independent per-app windows."""

    def __init__(self, app, office=None):
        super().__init__(application=app, title='Workspace', resizable=True)
        self.app = app
        self.office = office
        self.service = None
        self.apps = []
        self.app_windows = {}
        self.closed = False
        self.loading = False
        self.loaded = False
        self.retry_source = None
        self.set_default_size(860, 680)
        self.set_size_request(520, 400)

        toolbar = Adw.ToolbarView()
        header = Adw.HeaderBar()
        header.add_css_class('flat')
        header.set_title_widget(Adw.WindowTitle(title='App workspace', subtitle='Run phone apps in their own windows'))
        display_buttons = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=6)
        self.phone_button = Gtk.Button(label='Phone mirror')
        self.phone_button.set_tooltip_text('Open the phone screen mirror')
        self.phone_button.connect('clicked', lambda *_: self._open_display('phone'))
        display_buttons.append(self.phone_button)
        self.desktop_button = Gtk.Button(label='Desktop mode')
        self.desktop_button.set_tooltip_text('Open vivo desktop mode')
        self.desktop_button.connect('clicked', lambda *_: self._open_display('desktop'))
        display_buttons.append(self.desktop_button)
        header.pack_end(display_buttons)
        toolbar.add_top_bar(header)

        content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        content.set_margin_top(10)
        content.set_margin_bottom(10)
        content.set_margin_start(12)
        content.set_margin_end(12)
        self.search = Gtk.SearchEntry(placeholder_text='Search phone apps')
        self.search.connect('search-changed', lambda *_: self._filter())
        content.append(self.search)
        self.status = Gtk.Label(label='Starting workspace helper…', xalign=0)
        self.status.add_css_class('muted')
        content.append(self.status)
        self.scroll = Gtk.ScrolledWindow(vexpand=True, hexpand=True)
        self.flow = Gtk.FlowBox()
        self.flow.set_selection_mode(Gtk.SelectionMode.NONE)
        self.flow.set_homogeneous(False)
        self.flow.set_max_children_per_line(4)
        self.flow.set_min_children_per_line(2)
        self.flow.set_row_spacing(8)
        self.flow.set_column_spacing(8)
        self.flow.set_margin_top(4)
        self.flow.set_margin_bottom(4)
        self.flow.set_valign(Gtk.Align.START)
        self.scroll.set_child(self.flow)
        content.append(self.scroll)
        toolbar.set_content(content)
        self.set_content(toolbar)
        self.connect('close-request', self._close_request)
        GLib.idle_add(self._begin)

    def _set_status(self, text):
        def update():
            if self.closed:
                return False
            self.status.set_text(str(text))
            self.status.set_visible(bool(text))
            return False
        GLib.idle_add(update)

    def _begin(self):
        if self.loading:
            return False
        self.loading = True
        self._set_status('Connecting to phone apps…')
        def work():
            try:
                service = self.app.ensure_workspace()
                response = service.call({'op': 'apps'}, timeout=20.0)
                self.service = service
                apps = response.get('apps', [])
                if not isinstance(apps, list):
                    raise RuntimeError('Workspace returned an invalid app list.')
                GLib.idle_add(self._loaded, apps)
            except (OSError, ValueError, RuntimeError) as error:
                GLib.idle_add(self._load_failed, str(error))
        threading.Thread(target=work, daemon=True, name='vokit-workspace-apps').start()
        return False

    def _load_failed(self, error):
        self.loading = False
        if not self.closed:
            self._set_status(error + ' Retrying when the phone is available…')
            if self.retry_source is None:
                self.retry_source = GLib.timeout_add_seconds(3, self._retry)
        return False

    def _retry(self):
        if self.closed or self.loaded:
            self.retry_source = None
            return False
        self.retry_source = None
        self._begin()
        return False

    def retry_now(self):
        if self.closed or self.loaded:
            return
        if self.retry_source is not None:
            GLib.source_remove(self.retry_source)
            self.retry_source = None
        if not self.loading:
            self._begin()

    def _loaded(self, apps):
        self.loading = False
        self.loaded = True
        if self.closed:
            return False
        self.apps = [app for app in apps if isinstance(app, dict)]
        self._populate(self.apps)
        self._set_status(f'{len(self.apps)} apps available' if self.apps else 'No launchable apps found.')
        return False

    def _populate(self, apps):
        while True:
            child = self.flow.get_first_child()
            if child is None:
                break
            self.flow.remove(child)
        for info in apps:
            button = Gtk.Button()
            button.add_css_class('flat')
            content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6)
            content.set_halign(Gtk.Align.CENTER)
            content.set_valign(Gtk.Align.CENTER)
            content.set_size_request(150, 104)
            image = Gtk.Image(icon_name='application-x-executable-symbolic', pixel_size=42)
            icon = info.get('icon')
            if isinstance(icon, str) and icon:
                try:
                    texture = Gdk.Texture.new_from_bytes(GLib.Bytes.new(base64.b64decode(icon, validate=True)))
                    image.set_from_paintable(texture)
                    image.set_pixel_size(48)
                except (ValueError, TypeError, GLib.Error):
                    pass
            content.append(image)
            text = Gtk.Label(label=str(info.get('label', info.get('package', ''))))
            text.set_ellipsize(Pango.EllipsizeMode.END)
            text.set_max_width_chars(18)
            text.set_justify(Gtk.Justification.CENTER)
            text.set_wrap(True)
            content.append(text)
            button.set_child(content)
            button.set_tooltip_text(str(info.get('package', '')))
            button.connect('clicked', lambda _button, current=info: self._open_app(current))
            child = Gtk.FlowBoxChild()
            child.set_child(button)
            self.flow.append(child)
        self.flow.show()

    def _filter(self):
        query = self.search.get_text().strip().lower()
        if not query:
            self._populate(self.apps)
            return
        filtered = []
        for info in self.apps:
            text = f"{info.get('label', '')} {info.get('package', '')}".lower()
            if query in text:
                filtered.append(info)
        self._populate(filtered)

    def _open_display(self, mode):
        if not self.office:
            return
        if mode == 'desktop':
            self.office._open_desktop()
        else:
            self.office._open_phone_display()

    def _open_app(self, info):
        if not self.service:
            return
        package = str(info.get('package', ''))
        existing = self.app_windows.get(package)
        if existing is not None:
            existing.present()
            return
        def closed(window):
            self.app_windows.pop(package, None)
        window = WorkspaceAppWindow(self.get_application(), self.service, info, closed)
        self.app_windows[package] = window
        window.present()

    def _close_request(self, *_):
        self.set_visible(False)
        return True
