from kivy.clock import Clock
from kivy.graphics import Callback, Color, Fbo, Rectangle
from kivy.graphics.texture import Texture
from kivy.uix.widget import Widget
from kivy.utils import platform

from .shaders import OES_FRAGMENT_SHADER

if platform == "android":
    from android.runnable import run_on_ui_thread  # type: ignore

    from .listeners import (
        ContextMenuCallback,
        DownloadProgressCallback,
        DownloadRequestCallback,
        FrameReadyCallback,
        FullScreenCallback,
        GLES11Ext,
        MotionEvent,
        NativeWebView,
        NewTabCallback,
        PageInfoCallback,
        PermissionCallback,
        ProgressCallback,
        PythonActivity,
    )
else:
    run_on_ui_thread = lambda func: func
    GLES11Ext = type("MockGLES11Ext", (), {"GL_TEXTURE_EXTERNAL_OES": 36197})()
    NativeWebView = None


class NfsWebviewWidget(Widget):
    def __init__(self, url="https://google.com", **kwargs):
        self.register_event_type("on_progress")
        self.register_event_type("on_download_progress")
        self.register_event_type("on_fullscreen_enter")
        self.register_event_type("on_fullscreen_exit")
        self.register_event_type("on_download_request")
        self.register_event_type("on_context_menu")
        self.register_event_type("on_url_changed")
        self.register_event_type("on_icon_changed")
        self.register_event_type("on_new_tab_request")
        self.register_event_type("on_permission_request")
        self.register_event_type("on_permission_result")
        self.register_event_type("on_permission_request_canceled")
        super().__init__(**kwargs)
        self.home_url = url
        self.url = url
        self.native_webview = None
        self._gl_attached = False
        self._active_touches = {}
        self._pending_moves = {}
        self._move_trigger = Clock.create_trigger(self._flush_pending_moves, -1)

        init_w = max(1, int(round(self.width)))
        init_h = max(1, int(round(self.height)))
        self._native_width = init_w
        self._native_height = init_h

        self.oes_texture = Texture(
            width=init_w,
            height=init_h,
            target=GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            colorfmt="rgba",
        )
        fbo_kwargs = {"size": (init_w, init_h)}
        if platform == "android":
            fbo_kwargs["fs"] = OES_FRAGMENT_SHADER
        self.fbo = Fbo(**fbo_kwargs)

        self.canvas.add(self.fbo)

        with self.fbo:
            Color(1, 1, 1, 1)
            self.oes_binder = Callback(lambda instr: self.oes_texture.bind())
            self.fbo_rect = Rectangle(size=self.fbo.size)

        self.fbo["oes_sampler"] = 1

        with self.canvas:
            Color(1, 1, 1, 1)
            self.widget_rect = Rectangle(
                size=self.size, pos=self.pos, texture=self.fbo.texture
            )

        if platform == "android":
            self.create_java_webview()

        self.bind(size=self.on_size, pos=self.on_pos)

    @run_on_ui_thread
    def create_java_webview(self):
        context = PythonActivity.mActivity
        init_w, init_h = self._native_width, self._native_height
        self.native_webview = NativeWebView(context, init_w, init_h)
        self._java_frame_listener = FrameReadyCallback(self.update_gl_surface)
        self.native_webview.setOnFrameReadyListener(self._java_frame_listener)
        self._java_progress_listener = ProgressCallback(self._dispatch_progress)
        self.native_webview.setOnProgressListener(self._java_progress_listener)
        self._java_download_listener = DownloadProgressCallback(
            self._dispatch_download_progress
        )
        self.native_webview.setOnDownloadProgressListener(self._java_download_listener)
        self._fs_listener = FullScreenCallback(
            self._dispatch_fs_enter, self._dispatch_fs_exit
        )
        self.native_webview.setOnFullScreenListener(self._fs_listener)
        self._java_request_listener = DownloadRequestCallback(
            self._dispatch_download_request
        )
        self.native_webview.setOnDownloadRequestedListener(self._java_request_listener)
        self._java_context_listener = ContextMenuCallback(self._dispatch_context_menu)
        self.native_webview.setOnContextMenuRequestedListener(
            self._java_context_listener
        )
        self._java_page_info_listener = PageInfoCallback(
            self._dispatch_url_changed, self._dispatch_icon_changed
        )
        self.native_webview.setOnPageInfoListener(self._java_page_info_listener)
        self._java_new_tab_listener = NewTabCallback(self._dispatch_new_tab)
        self.native_webview.setOnNewTabRequestedListener(self._java_new_tab_listener)
        self._java_permission_listener = PermissionCallback(
            self._dispatch_permission_request,
            self._dispatch_permission_result,
            self._dispatch_permission_request_canceled,
        )
        self.native_webview.setOnPermissionRequestedListener(
            self._java_permission_listener
        )
        if self._native_width != init_w or self._native_height != init_h:
            self.native_webview.resize(self._native_width, self._native_height)
        self.native_webview.loadUrl(self.url)

    def update_gl_surface(self, dt=None):
        if not self.native_webview:
            return

        if not self._gl_attached:
            try:
                self.native_webview.attachGL(self.oes_texture.id)
                self._gl_attached = True
            except Exception:
                Clock.schedule_once(self.update_gl_surface, 0)
                return

        if self.native_webview.updateTexImage():
            self.oes_binder.ask_update()
            self.fbo.ask_update()
            self.canvas.ask_update()

    def on_size(self, instance, value):
        w, h = int(round(value[0])), int(round(value[1]))
        if w <= 0 or h <= 0:
            return

        self._native_width = w
        self._native_height = h
        self.fbo.size = (w, h)
        if hasattr(self, "fbo_rect"):
            self.fbo_rect.size = (w, h)

        if hasattr(self, "widget_rect"):
            self.widget_rect.size = value
            if self.fbo.texture is not None:
                self.widget_rect.texture = self.fbo.texture

        self.oes_binder.ask_update()
        self.fbo.ask_update()
        self.canvas.ask_update()

        if platform == "android" and self.native_webview:
            self.resize_native_view(w, h)

    def _rebind_texture(self, dt):
        if hasattr(self, "widget_rect") and self.fbo.texture is not None:
            self.widget_rect.texture = self.fbo.texture

    def on_pos(self, instance, value):
        if hasattr(self, "widget_rect"):
            self.widget_rect.pos = value

    def _to_native_coords(self, touch):
        w = self.width if self.width > 0 else 1.0
        h = self.height if self.height > 0 else 1.0
        nx = (touch.x - self.x) * (self._native_width / w)
        ny = (self.height - (touch.y - self.y)) * (self._native_height / h)
        nx = max(0.0, min(float(self._native_width), float(nx)))
        ny = max(0.0, min(float(self._native_height), float(ny)))
        return nx, ny

    def _flush_pending_moves(self, dt=None):
        if not self._pending_moves:
            return
        pending = list(self._pending_moves.items())
        self._pending_moves.clear()
        if platform == "android" and self.native_webview:
            for uid, (nx, ny) in pending:
                self._active_touches[uid] = (nx, ny)
                self.native_webview.injectTouchMove(int(uid), nx, ny)

    def on_touch_down(self, touch):
        if not self.collide_point(*touch.pos):
            return super().on_touch_down(touch)

        if getattr(touch, "is_mouse_scrolling", False):
            if platform == "android" and self.native_webview:
                nx, ny = self._to_native_coords(touch)
                hscroll, vscroll = 0.0, 0.0
                if touch.button == "scrollup":
                    vscroll = 1.0
                elif touch.button == "scrolldown":
                    vscroll = -1.0
                elif touch.button == "scrollleft":
                    hscroll = -1.0
                elif touch.button == "scrollright":
                    hscroll = 1.0
                if hscroll != 0.0 or vscroll != 0.0:
                    self.native_webview.injectScrollEvent(nx, ny, hscroll, vscroll)
            return True

        self._flush_pending_moves()
        touch.grab(self)
        nx, ny = self._to_native_coords(touch)
        self._active_touches[touch.uid] = (nx, ny)
        if platform == "android" and self.native_webview:
            self.native_webview.injectTouchDown(int(touch.uid), nx, ny)
        return True

    def on_touch_move(self, touch):
        if touch.grab_current is self:
            nx, ny = self._to_native_coords(touch)
            prev = self._pending_moves.get(
                touch.uid, self._active_touches.get(touch.uid)
            )
            if prev is not None and prev[0] == nx and prev[1] == ny:
                return True
            self._pending_moves[touch.uid] = (nx, ny)
            self._move_trigger()
            return True
        return super().on_touch_move(touch)

    def on_touch_up(self, touch):
        if touch.grab_current is self:
            touch.ungrab(self)
            nx, ny = self._to_native_coords(touch)
            pending_pos = self._pending_moves.pop(touch.uid, None)
            self._active_touches.pop(touch.uid, None)
            if platform == "android" and self.native_webview:
                if pending_pos is not None:
                    self.native_webview.injectTouchMove(
                        int(touch.uid), pending_pos[0], pending_pos[1]
                    )
                self.native_webview.injectTouchUp(int(touch.uid), nx, ny)
            return True
        if touch.uid in self._active_touches:
            self._pending_moves.pop(touch.uid, None)
            nx, ny = self._to_native_coords(touch)
            self._active_touches.pop(touch.uid, None)
            if platform == "android" and self.native_webview:
                self.native_webview.injectTouchCancel(int(touch.uid), nx, ny)
        return super().on_touch_up(touch)

    def on_touch_cancel(self, touch):
        if touch.grab_current is self:
            touch.ungrab(self)
        self._pending_moves.pop(touch.uid, None)
        if touch.uid in self._active_touches:
            nx, ny = self._to_native_coords(touch)
            self._active_touches.pop(touch.uid, None)
            if platform == "android" and self.native_webview:
                self.native_webview.injectTouchCancel(int(touch.uid), nx, ny)
            return True
        return False

    @run_on_ui_thread
    def resize_native_view(self, w, h):
        self.native_webview.resize(w, h)

    def dispatch_native_touch(self, action, x, y):
        if self.native_webview:
            self.native_webview.injectTouchEvent(action, float(x), float(y))

    def eval_js(self, script):
        if self.native_webview and platform == "android":
            self.native_webview.evaluateJavascript(script)

    def load_url(self, url):
        self.url = url
        if self.native_webview and platform == "android":
            self.native_webview.loadUrl(url)

    def _dispatch_url_changed(self, url):
        self.url = url
        self.dispatch("on_url_changed", url)

    def _dispatch_icon_changed(self, icon_path):
        self.dispatch("on_icon_changed", icon_path)

    def on_url_changed(self, url):
        pass

    def on_icon_changed(self, icon_path):
        pass

    def get_current_url(self):
        """Synchronously ask Java for the current URL."""
        if self.native_webview and platform == "android":
            return self.native_webview.getCurrentUrl()
        return self.url

    def reload(self):
        if self.native_webview and platform == "android":
            self.native_webview.reload()

    def go_home(self):
        if hasattr(self, "home_url"):
            self.load_url(self.home_url)

    def can_go_back(self):
        if self.native_webview and platform == "android":
            return self.native_webview.canGoBack()
        return False

    def go_back(self):
        if self.native_webview and platform == "android":
            self.native_webview.goBack()

    def can_go_forward(self):
        if self.native_webview and platform == "android":
            return self.native_webview.canGoForward()
        return False

    def go_forward(self):
        if self.native_webview and platform == "android":
            self.native_webview.goForward()

    def is_full_screen(self):
        if self.native_webview and platform == "android":
            return self.native_webview.isFullScreen()
        return False

    def exit_full_screen(self):
        if self.native_webview and platform == "android":
            self.native_webview.exitFullScreen()

    def pause_webview(self):
        if self.native_webview and platform == "android":
            self.native_webview.pause()

    def resume_webview(self):
        if self.native_webview and platform == "android":
            self.native_webview.resume()

    def destroy_webview(self):
        if self.native_webview and platform == "android":
            self.native_webview.destroy()

    def _dispatch_progress(self, progress):
        self.dispatch("on_progress", progress)

    def on_progress(self, progress):
        pass

    def _dispatch_download_progress(self, file_name, progress):
        self.dispatch("on_download_progress", file_name, progress)

    def on_download_progress(self, file_name, progress):
        pass

    def _dispatch_download_request(self, url, userAgent, contentDisposition, mimetype):
        self.dispatch(
            "on_download_request", url, userAgent, contentDisposition, mimetype
        )

    def on_download_request(self, url, userAgent, contentDisposition, mimetype):
        pass

    def proceed_with_download(self, url, userAgent, contentDisposition, mimetype):
        if self.native_webview and platform == "android":
            self.native_webview.executeDownload(
                url, userAgent, contentDisposition, mimetype
            )

    def _dispatch_fs_enter(self):
        self.dispatch("on_fullscreen_enter")

    def _dispatch_fs_exit(self):
        self.dispatch("on_fullscreen_exit")

    def on_fullscreen_enter(self):
        pass

    def on_fullscreen_exit(self):
        pass

    def _dispatch_context_menu(self, hit_type, extra):
        self.dispatch("on_context_menu", hit_type, extra)

    def on_context_menu(self, hit_type, extra):
        pass

    def _dispatch_new_tab(self, url):
        self.dispatch("on_new_tab_request", url)

    def on_new_tab_request(self, url):
        pass

    def _dispatch_permission_request(self, request_id, origin, resources):
        self.dispatch("on_permission_request", request_id, origin, resources)

    def _dispatch_permission_result(
        self, request_id, origin, granted_resources, denied_resources
    ):
        self.dispatch(
            "on_permission_result",
            request_id,
            origin,
            granted_resources,
            denied_resources,
        )

    def _dispatch_permission_request_canceled(self, request_id):
        self.dispatch("on_permission_request_canceled", request_id)

    def on_permission_request(self, request_id, origin, resources):
        if not self.get_property_observers("on_permission_request"):
            self.deny_permission(request_id)

    def on_permission_result(
        self, request_id, origin, granted_resources, denied_resources
    ):
        pass

    def on_permission_request_canceled(self, request_id):
        pass

    def grant_permission(self, request_id, resources=None, retain=False):
        if resources is not None and not isinstance(resources, str):
            resource_list = [str(r) for r in resources if r]
            if not resource_list:
                self.deny_permission(request_id, retain=retain)
                return
            resources_csv = ",".join(resource_list)
        elif isinstance(resources, str):
            if not resources.strip():
                self.deny_permission(request_id, retain=retain)
                return
            resources_csv = resources
        else:
            resources_csv = ""

        if self.native_webview and platform == "android":
            self.native_webview.grantPermission(
                int(request_id), resources_csv, bool(retain)
            )

    def deny_permission(self, request_id, retain=False):
        if self.native_webview and platform == "android":
            self.native_webview.denyPermission(int(request_id), bool(retain))
