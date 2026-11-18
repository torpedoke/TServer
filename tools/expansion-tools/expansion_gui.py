"""Desktop front end for the expansion package builder. Python 3.11+ with Tk."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import queue
import re
import subprocess
import sys
import threading
import tkinter as tk
from tkinter import filedialog, font, messagebox, simpledialog, ttk
import uuid

import game_expansion as expansion


class ExpansionWindow:
    def __init__(self, root: tk.Tk):
        self.root = root
        root.title("网游扩展包打包工具")
        root.minsize(720, 665)
        root.geometry("860x735")
        root.protocol("WM_DELETE_WINDOW", self._close)

        self.app_id = tk.StringVar(root)
        self.name = tk.StringVar(root)
        self.version = tk.StringVar(root, "1.0.0")
        self.theme_path = tk.StringVar(root)
        self.output_path = tk.StringVar(root)
        self.status = tk.StringVar(root, "选择美术包和输出位置后即可打包。")
        self.result_text = tk.StringVar(root, "打包完成后，这里会显示 ZIP 和发布资料。")
        self.mod_sources: dict[str, Path] = {}
        self.inputs: list[ttk.Widget] = []
        self.events: queue.Queue = queue.Queue()
        self.building = False
        self.result: dict[str, str] | None = None

        self._style()
        header = ttk.Frame(root, style="Header.TFrame", padding=(24, 16))
        header.pack(fill="x")
        ttk.Label(header, text="网游扩展包打包工具", style="Header.TLabel").pack(anchor="w")

        body = ttk.Frame(root, padding=(20, 10, 20, 12))
        body.pack(fill="both", expand=True)
        body.columnconfigure(0, weight=1)
        body.rowconfigure(1, weight=1)

        game = self._section(body, "网游信息", 0)
        game.columnconfigure(1, weight=1)
        ttk.Label(game, text="网游 ID").grid(row=0, column=0, sticky="w", padx=(0, 10))
        app_id_entry = self._entry(game, self.app_id)
        app_id_entry.grid(row=0, column=1, columnspan=3, sticky="ew")
        ttk.Label(game, text="从开放平台的网游卡片复制。App Key 和 Secret 仅供服务端调用。", style="Muted.TLabel").grid(
            row=1, column=1, columnspan=3, sticky="w", pady=(4, 0))
        ttk.Label(game, text="游戏名称").grid(row=2, column=0, sticky="w", pady=(8, 0))
        self._entry(game, self.name).grid(row=2, column=1, sticky="ew", pady=(8, 0))
        ttk.Label(game, text="版本").grid(row=2, column=2, padx=(18, 8), pady=(8, 0))
        self._entry(game, self.version, width=16).grid(row=2, column=3, sticky="ew", pady=(8, 0))

        inputs = self._section(body, "打包内容", 1, expand=True)
        inputs.columnconfigure(1, weight=1)
        inputs.rowconfigure(2, weight=1)
        ttk.Label(inputs, text="美术包").grid(row=0, column=0, sticky="w", padx=(0, 10))
        self._entry(inputs, self.theme_path).grid(row=0, column=1, sticky="ew")
        self._button(inputs, "选文件…", self._choose_theme).grid(row=0, column=2, padx=(8, 0))
        self._button(inputs, "选目录…", lambda: self._choose_theme(directory=True)).grid(row=0, column=3, padx=(6, 0))
        ttk.Label(inputs, text="支持 .rwtheme、.zip 或含 theme.toml 的目录", style="Muted.TLabel").grid(
            row=1, column=1, columnspan=3, sticky="w", pady=(4, 8))
        self.mods = ttk.Treeview(inputs, columns=("id", "path"), show="headings", height=5, selectmode="extended")
        self.mods.heading("id", text="模组 ID（可选添加）")
        self.mods.heading("path", text="来源路径")
        self.mods.column("id", width=152, minwidth=122, stretch=False)
        self.mods.column("path", width=480, minwidth=180)
        self.mods.grid(row=2, column=0, columnspan=4, sticky="nsew")
        scroll = ttk.Scrollbar(inputs, command=self.mods.yview)
        self.mods.configure(yscrollcommand=scroll.set)
        scroll.grid(row=2, column=4, sticky="ns")
        self.mods.bind("<<TreeviewSelect>>", lambda _: self._update_controls())
        self.mods.bind("<Double-1>", self._edit_on_double_click)
        self.mods.bind("<Return>", lambda _: self._edit_mod_id())
        self.mods.bind("<Delete>", lambda _: self._remove_mods())

        mod_actions = ttk.Frame(inputs)
        mod_actions.grid(row=3, column=0, columnspan=4, sticky="ew", pady=(7, 0))
        self._button(mod_actions, "添加模组文件…", self._add_mod_files).pack(side="left")
        self._button(mod_actions, "添加模组目录…", self._add_mod_directory).pack(side="left", padx=(6, 0))
        self.edit_mod = self._button(mod_actions, "修改 ID…", self._edit_mod_id)
        self.edit_mod.pack(side="left", padx=(6, 0))
        self.remove_mod = self._button(mod_actions, "移除", self._remove_mods)
        self.remove_mod.pack(side="left", padx=(6, 0))

        output = self._section(body, "输出", 2)
        output.columnconfigure(1, weight=1)
        ttk.Label(output, text="扩展包 ZIP").grid(row=0, column=0, sticky="w", padx=(0, 10))
        self._entry(output, self.output_path).grid(row=0, column=1, sticky="ew")
        self._button(output, "选择位置…", self._choose_output).grid(row=0, column=2, padx=(8, 0))
        ttk.Label(output, text="同时生成同名 .publish.json，供开放平台发布和绑定使用。", style="Muted.TLabel").grid(
            row=1, column=1, columnspan=2, sticky="w", pady=(4, 0))

        submit = ttk.Frame(body)
        submit.grid(row=3, column=0, sticky="ew", pady=(3, 8))
        self.build_button = self._button(submit, "开始打包", self.start_build, style="Primary.TButton")
        self.build_button.pack(side="right", padx=(12, 0))
        self.progress = ttk.Progressbar(submit, mode="indeterminate", length=125)
        self.progress.pack(side="right")
        ttk.Label(submit, textvariable=self.status, style="Muted.TLabel").pack(side="left", fill="x", expand=True)

        result_panel = self._section(body, "打包结果", 4, bottom=0)
        result_label = ttk.Label(result_panel, textvariable=self.result_text, style="Muted.TLabel", justify="left")
        result_label.pack(anchor="w", fill="x")
        result_label.bind("<Configure>", lambda event: result_label.configure(wraplength=event.width))
        result_actions = ttk.Frame(result_panel)
        result_actions.pack(fill="x", pady=(6, 0))
        self.result_buttons = []
        for title, action in (
            ("打开输出目录", self._open_output),
            ("复制发布 JSON", self._copy_publish),
            ("复制 SHA-256", self._copy_digest),
        ):
            button = ttk.Button(result_actions, text=title, command=action)
            button.pack(side="left", padx=(0, 6))
            self.result_buttons.append(button)
        self._update_controls()
        app_id_entry.focus_set()

    def _style(self):
        if sys.platform == "win32":
            font.nametofont("TkDefaultFont").configure(family="Microsoft YaHei UI", size=10)
            font.nametofont("TkTextFont").configure(family="Microsoft YaHei UI", size=10)
        style = ttk.Style(self.root)
        style.theme_use("clam")
        style.configure("Header.TFrame", background="#172b42")
        style.configure("Header.TLabel", background="#172b42", foreground="white",
                        font=(font.nametofont("TkDefaultFont").actual("family"), 16, "bold"))
        style.configure("Muted.TLabel", foreground="#3c4d61")
        style.configure("Primary.TButton", background="#1559a6", foreground="white", padding=(18, 6))
        style.map("Primary.TButton", background=[("disabled", "#879bb0"), ("active", "#104883")])
        style.configure("Treeview", rowheight=27)

    @staticmethod
    def _section(parent, title, row, *, expand=False, bottom=8):
        panel = ttk.LabelFrame(parent, text=title, padding=(10, 7))
        panel.grid(row=row, column=0, sticky="nsew" if expand else "ew", pady=(0, bottom))
        return panel

    def _entry(self, parent, value, **options):
        entry = ttk.Entry(parent, textvariable=value, **options)
        self.inputs.append(entry)
        return entry

    def _button(self, parent, title, action, **options):
        button = ttk.Button(parent, text=title, command=action, **options)
        self.inputs.append(button)
        return button

    def _update_controls(self):
        if not hasattr(self, "result_buttons"):
            return
        for widget in self.inputs:
            widget.state(["disabled"] if self.building else ["!disabled"])
        selected = len(self.mods.selection())
        self.edit_mod.state(["!disabled"] if selected == 1 and not self.building else ["disabled"])
        self.remove_mod.state(["!disabled"] if selected and not self.building else ["disabled"])
        for button in self.result_buttons:
            button.state(["!disabled"] if self.result and not self.building else ["disabled"])

    def _choose_theme(self, directory=False):
        if directory:
            path = filedialog.askdirectory(parent=self.root, title="选择美术包目录", mustexist=True)
        else:
            path = filedialog.askopenfilename(parent=self.root, title="选择美术包文件",
                                              filetypes=[("美术包", ("*.rwtheme", "*.zip")), ("所有文件", "*")])
        if path:
            self.theme_path.set(path)

    def _choose_output(self):
        current = self.output_path.get().strip()
        if current:
            base = Path(current)
            initial = {"initialfile": base.name}
            if base.parent.is_dir():
                initial["initialdir"] = str(base.parent)
        else:
            name = re.sub(r'[\x00-\x1f<>:"/\\|?*]', "-", self.name.get()).strip(" .-")
            version = self.version.get().strip()
            version = version if expansion.VERSION.fullmatch(version) else "1.0.0"
            initial = {"initialfile": f"expansion-{name[:60] or 'game'}-{version}.zip"}
        path = filedialog.asksaveasfilename(parent=self.root, title="选择扩展包输出位置", defaultextension=".zip",
                                            filetypes=[("网游扩展包", "*.zip")], **initial)
        if path:
            self.output_path.set(path)

    def _add_mod_files(self):
        paths = filedialog.askopenfilenames(parent=self.root, title="选择一个或多个模组",
                                            filetypes=[("模组文件", ("*.rwmod", "*.zip")), ("所有文件", "*")])
        self._add_mods(paths)

    def _add_mod_directory(self):
        path = filedialog.askdirectory(parent=self.root, title="选择包含 mod-info.txt 的模组目录", mustexist=True)
        if path:
            self._add_mods((path,))

    def _add_mods(self, paths):
        if self.building:
            return
        existing = set(self.mod_sources.values())
        try:
            unique = dict.fromkeys(Path(path).resolve() for path in paths)
        except (OSError, RuntimeError) as error:
            messagebox.showerror("无法读取模组路径", str(error), parent=self.root)
            return
        added = [path for path in unique if path not in existing]
        if len(existing) + len(added) > 64:
            messagebox.showerror("模组数量超限", "一个扩展包最多包含 64 个模组。", parent=self.root)
            return
        used_ids = {self.mods.set(row, "id") for row in self.mod_sources}
        for path in added:
            name = path.name if path.is_dir() else path.stem
            base = re.sub(r"[^a-z0-9_-]+", "-", name.lower()).strip("-_") or "mod"
            if not base[0].isalpha():
                base = "mod-" + base
            base = base[:60]
            mod_id = base
            suffix = 2
            while mod_id in used_ids:
                mod_id = f"{base}-{suffix}"
                suffix += 1
            used_ids.add(mod_id)
            row = self.mods.insert("", "end", values=(mod_id, str(path)))
            self.mod_sources[row] = path
        if added:
            self.mods.see(row)
            self.mods.selection_set(row)
            self._update_controls()
        if len(unique) > len(added):
            self.status.set("已跳过重复的模组来源。")

    def _edit_on_double_click(self, event):
        row = self.mods.identify_row(event.y)
        if row and self.mods.identify_region(event.x, event.y) == "cell" and not self.building:
            self.mods.selection_set(row)
            self._edit_mod_id()

    def _edit_mod_id(self):
        selected = self.mods.selection()
        if self.building or len(selected) != 1:
            return
        row = selected[0]
        value = simpledialog.askstring("修改模组 ID", "小写英文字母开头，可包含数字、连字符和下划线。",
                                       initialvalue=self.mods.set(row, "id"), parent=self.root)
        if value is None:
            return
        value = value.strip()
        if not expansion.ID.fullmatch(value):
            messagebox.showerror("模组 ID 无效", "请输入 1 到 64 个符合格式的字符。", parent=self.root)
        elif any(other != row and self.mods.set(other, "id") == value for other in self.mod_sources):
            messagebox.showerror("模组 ID 重复", f"已存在 ID 为 {value} 的模组。", parent=self.root)
        else:
            self.mods.set(row, "id", value)

    def _remove_mods(self):
        if not self.building:
            for row in self.mods.selection():
                self.mod_sources.pop(row)
                self.mods.delete(row)
            self._update_controls()

    def _build_args(self):
        try:
            app_id = str(uuid.UUID(self.app_id.get().strip()))
        except ValueError as error:
            raise ValueError("请在开放平台的网游卡片点击「复制网游 ID」，粘贴 UUID。") from error
        name = self.name.get().strip()
        version = self.version.get().strip()
        if not 1 <= len(name) <= 128:
            raise ValueError("请输入 1 到 128 个字符的游戏名称。")
        if not expansion.VERSION.fullmatch(version):
            raise ValueError("请输入有效版本，例如 1.0.0。")
        raw_theme = self.theme_path.get().strip()
        theme = Path(raw_theme).expanduser().resolve()
        if not raw_theme or not (theme.is_file() or theme.is_dir()):
            raise ValueError("请选择有效的美术包文件或目录。")
        raw_output = self.output_path.get().strip()
        output = Path(raw_output).expanduser().resolve()
        if not raw_output or output.suffix.lower() != ".zip" or output.is_dir():
            raise ValueError("请选择以 .zip 结尾的输出文件。")
        for source in (theme, *self.mod_sources.values()):
            if output == source or (source.is_dir() and output.is_relative_to(source)):
                raise ValueError("请把输出 ZIP 保存到所选素材目录之外，避免把生成的文件打进扩展包。")
        mods = [f"{self.mods.set(row, 'id')}={path}" for row, path in self.mod_sources.items()]
        return argparse.Namespace(game_app_id=app_id, name=name, version=version, mod=mods,
                                  theme=str(theme), output=str(output))

    def start_build(self):
        if self.building:
            return
        try:
            args = self._build_args()
        except (ValueError, OSError, RuntimeError) as error:
            messagebox.showerror("检查打包信息", str(error), parent=self.root)
            return
        self.result = None
        self.building = True
        self._update_controls()
        self.status.set("正在准备打包…")
        self.result_text.set("打包中…")
        self.progress.start(40)
        threading.Thread(target=self._build, args=(args,), daemon=True).start()
        self.root.after(75, self._poll)

    def _build(self, args):
        try:
            result = expansion.build(args, progress=lambda message: self.events.put(("progress", message)))
        except Exception as error:
            self.events.put(("error", str(error) or type(error).__name__))
        else:
            self.events.put(("complete", result))

    def _poll(self):
        while True:
            try:
                kind, value = self.events.get_nowait()
            except queue.Empty:
                if self.building:
                    self.root.after(75, self._poll)
                return
            if kind == "progress":
                self.status.set(value)
                continue
            self.building = False
            self.progress.stop()
            if kind == "complete":
                self.result = value
                archive = Path(value["archive"])
                self.status.set(f"打包成功 · 版本 {value['version']}")
                self.result_text.set(f"ZIP  {archive.name}\n发布资料  {Path(value['publish']).name}")
            else:
                self.status.set("打包失败。调整输入后可以重试。")
                self.result_text.set(_build_error(value))
            self._update_controls()

    def _open_output(self):
        if not self.result:
            return
        directory = str(Path(self.result["archive"]).parent)
        try:
            if sys.platform == "win32":
                os.startfile(directory)
            else:
                subprocess.Popen(["open" if sys.platform == "darwin" else "xdg-open", directory])
        except OSError as error:
            messagebox.showerror("无法打开目录", str(error), parent=self.root)

    def _copy(self, value, description):
        self.root.clipboard_clear()
        self.root.clipboard_append(value)
        self.status.set(f"已复制{description}。")

    def _copy_publish(self):
        if self.result:
            try:
                self._copy(Path(self.result["publish"]).read_text("utf-8"), "发布 JSON")
            except (OSError, UnicodeError) as error:
                messagebox.showerror("无法读取发布资料", str(error), parent=self.root)

    def _copy_digest(self):
        if self.result:
            self._copy(self.result["sha256"], " SHA-256")

    def _close(self):
        if self.building:
            self.status.set("正在写入扩展包，请等待本次打包结束。")
        else:
            self.root.destroy()


def _build_error(message: str) -> str:
    hints = {
        "This game/version was already published with different content": "同一网游和版本已有不同内容。请提高版本号后重试。",
        "Output exists with different content": "输出位置已有不同的 ZIP。请选择另一个输出文件名。",
        "Missing/oversized theme.toml": "美术包根目录缺少 theme.toml，或该文件超出大小限制。",
        "badly formed hexadecimal UUID string": "美术包缺少有效的 platformPackId，请核对 theme.toml。",
        "Mod requires root mod-info.txt": "模组根目录缺少 mod-info.txt。请选择实际模组目录或对应压缩包。",
        "File is not a zip file": "所选文件无法作为压缩包读取。请核对美术包和模组文件。",
    }
    return hints.get(message, message)


def main():
    root = tk.Tk()
    ExpansionWindow(root)
    root.mainloop()


if __name__ == "__main__":
    main()
