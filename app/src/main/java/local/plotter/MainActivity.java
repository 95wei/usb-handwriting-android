package local.plotter;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String USB_PERMISSION = "local.plotter.USB_PERMISSION";
    private static final int OPEN_WRITING = 10;
    private static final int OPEN_NOTE_TEXT = 11;
    private static final int FILE_LIMIT = 1024 * 1024;
    private static final int GOLD = 0xffc7a461;
    private static final int PAPER = 0xfffbf7ed;
    private static final String[] DEFAULT_NOTE = {"145", "180", "0", "0", "0", "0", "20", "0", "100"};
    private static final String TEMPLATE_PREFIX = "noteTemplate:";
    private final ExecutorService serial = Executors.newSingleThreadExecutor();
    private final ExecutorService files = Executors.newSingleThreadExecutor();
    private final DiagnosticLog diagnostics = new DiagnosticLog();
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final EditText[] fields = new EditText[DEFAULT_NOTE.length];
    private final List<String> fonts = new ArrayList<>();

    private UsbManager usb;
    private SharedPreferences prefs;
    private UsbDevice pendingDevice;
    private UsbDevice linkedDevice;
    private volatile GrblLink link;
    private WritingJob writing;
    private NoteLayout.Result notePreview;
    private FontCoverage fontCoverage;
    private NoteFormat noteFormat = NoteFormat.DEFAULT;
    private NoteEditor activeNoteEditor;
    private List<Integer> selectedFonts = Collections.emptyList();
    private int notePage;
    private String noteText = "", templateName = "默认";
    private boolean plotting, paused, stopping, busy, importing, showingNote, updatingFields, choosingFile;
    private boolean controllerReady, canClearController;
    private long draftRevision, previewRevision;
    private long startedAt, finishedAfter, estimatedSeconds;
    private int acceptedPercent;
    private volatile boolean alive = true;
    private String status = "尚未连接";
    private String runStatus = "", runningLabel = "", notePreviewLabel = "";
    private String fileLabel = "还没有导入写字文件";
    private String loadingLabel = "";
    private String controllerNotice = "";
    private int background, ink, muted, accent, onAccent, surface, border, error;
    private LinearLayout root, previewColumn, controls, top;
    private ScrollView scroll;
    private TextView statusView, controllerView, filename, dimensions, jobStatus;
    private TextView pageNumber, timing, percent, draftNotice, missingNotice;
    private LinearLayout pagination;
    private Button importButton, clearButton, previewButton, zoomButton, connectButton, recoveryButton, startButton,
            pauseButton, stopButton, previousPage, nextPage, templateButton, saveTemplateButton,
            deleteTemplateButton, editNoteButton, fontButton, arrangeButton;
    private ProgressBar progress;
    private SheetPreview preview;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!plotting) return;
            updateRunStats();
            clock.postDelayed(this, 500);
        }
    };

    private final BroadcastReceiver usbEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (USB_PERMISSION.equals(intent.getAction())) {
                UsbDevice selected = pendingDevice;
                pendingDevice = null;
                if (selected != null && usb.hasPermission(selected)) {
                    open(selected);
                } else {
                    busy = false;
                    status = "USB 访问未授权";
                    updateUi();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                UsbDevice detached = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (detached != null && detached.equals(linkedDevice)) {
                    if (link != null) link.requestAbort();
                    if (!plotting && (!busy || link != null)) disconnect("USB 已拔出");
                }
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        usb = (UsbManager) getSystemService(USB_SERVICE);
        prefs = getSharedPreferences("layout", MODE_PRIVATE);
        readFonts();
        selectedFonts = parseFonts(prefs.getString("noteFonts",
                Integer.toString(prefs.getInt("noteFont", defaultFont()))));
        noteText = prefs.getString("noteText", "");
        noteFormat = NoteFormat.decode(prefs.getString("noteFormat", ""));
        IntentFilter filter = new IntentFilter(USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbEvents, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(usbEvents, filter);
        buildUi();
    }

    private void readFonts() {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getAssets().open("fonts-index.txt"), StandardCharsets.UTF_8))) {
            for (String name; (name = reader.readLine()) != null;) fonts.add(name);
        } catch (IOException e) {
            fonts.clear();
            status = "字库索引读取失败";
        }
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        compose();
    }

    private void buildUi() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        background = dark ? 0xff101b19 : 0xffedf2ef;
        surface = dark ? 0xff1e2b27 : 0xfffcfdfb;
        ink = dark ? 0xffe2ede6 : 0xff152820;
        muted = dark ? 0xffb5c7be : 0xff4e6359;
        accent = dark ? 0xff9fdbba : 0xff18583e;
        onAccent = dark ? 0xff143427 : Color.WHITE;
        border = dark ? 0xff566c61 : 0xffb8c9c0;
        error = dark ? 0xffffb4a9 : 0xff9f2d25;
        getWindow().setStatusBarColor(background);
        getWindow().setNavigationBarColor(background);
        if (!dark) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        top = column();
        String appName = getApplicationInfo().loadLabel(getPackageManager()).toString();
        TextView title = label(appName, 29, ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        top.addView(title);
        statusView = label(status, 15, muted);
        statusView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        top.addView(statusView, spaced(-1, -2, 5));
        connectButton = button("连接写字机", false, v -> {
            if (link != null) disconnect("已断开写字机");
            else connect();
        });
        top.addView(connectButton, spaced(-1, -2, 12));
        controllerView = label("", 14, error);
        controllerView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        top.addView(controllerView, spaced(-1, -2, 6));
        recoveryButton = button("清除旧任务", false, v -> recoverController());
        top.addView(recoveryButton, spaced(-1, -2, 8));

        previewColumn = column();
        heading(previewColumn, "写字预览");
        filename = label(fileLabel, 15, muted);
        previewColumn.addView(filename, spaced(-1, -2, 6));
        draftNotice = label("排版已修改，点「更新预览」应用", 14, muted);
        previewColumn.addView(draftNotice, spaced(-1, -2, 4));
        missingNotice = label("", 14, error);
        missingNotice.setMinHeight(dp(48));
        missingNotice.setGravity(Gravity.CENTER_VERTICAL);
        missingNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        missingNotice.setOnClickListener(v -> showMissingFonts());
        previewColumn.addView(missingNotice, spaced(-1, -2, 4));
        preview = new SheetPreview(false);
        previewColumn.addView(preview, spaced(-1, ViewGroup.LayoutParams.WRAP_CONTENT, 10));
        dimensions = label("", 14, muted);
        previewColumn.addView(dimensions, spaced(-1, -2, 8));
        previousPage = button("上一页", false, v -> selectPage(notePage - 1));
        nextPage = button("下一页", false, v -> selectPage(notePage + 1));
        pageNumber = label("", 14, muted);
        pageNumber.setGravity(Gravity.CENTER);
        pagination = new LinearLayout(this);
        pagination.setGravity(Gravity.CENTER_VERTICAL);
        pagination.addView(previousPage);
        pagination.addView(pageNumber, new LinearLayout.LayoutParams(0, -2, 1));
        pagination.addView(nextPage);
        previewColumn.addView(pagination, spaced(-1, -2, 8));
        zoomButton = button("放大查看", false, v -> openZoomPreview());
        previewColumn.addView(zoomButton, spaced(-1, -2, 8));

        controls = column();
        buildNoteControls();
        heading(controls, "书写");
        importButton = button("打开 G-code", false, v -> chooseFile(OPEN_WRITING));
        clearButton = button("清除", false, v -> clearJob());
        controls.addView(pair(importButton, clearButton), spaced(-1, -2, 8));
        previewButton = button("预览", false, v -> showPreview());
        controls.addView(previewButton, spaced(-1, -2, 8));
        controls.addView(label("将抬起的笔尖对准书写区域左上角。开始时会把当前位置作为本次起点。", 14, muted),
                spaced(-1, -2, 8));
        startButton = button("开始书写", true, v -> confirmWriting());
        stopButton = button("终止", false, v -> stop());
        controls.addView(pair(startButton, stopButton), spaced(-1, -2, 10));
        pauseButton = button("暂停", false, v -> togglePause());
        controls.addView(pauseButton, spaced(-1, -2, 8));
        jobStatus = label("", 14, muted);
        jobStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        controls.addView(jobStatus, spaced(-1, -2, 8));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(accent));
        progress.setContentDescription("书写进度");
        progress.setMax(100);
        controls.addView(progress, spaced(-1, dp(12), 8));
        timing = label("", 14, muted);
        percent = label("0%", 14, muted);
        controls.addView(timing, spaced(-1, -2, 8));
        controls.addView(percent, spaced(-1, -2, 4));
        controls.addView(button("查看连接与运行记录", false, v -> showLog()), spaced(-1, -2, 8));
        compose();
        updateUi();
    }

    private void compose() {
        for (View v : new View[]{top, previewColumn, controls}) {
            if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
        }
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(background);
        scroll.setFillViewport(true);
        root = column();
        root.setPadding(dp(20), dp(18), dp(20), dp(26));
        root.setFocusableInTouchMode(true);
        root.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        int widthDp = getResources().getConfiguration().screenWidthDp;
        int available = widthDp > 1050 ? dp(1050) : ViewGroup.LayoutParams.MATCH_PARENT;
        ScrollView.LayoutParams layout = new ScrollView.LayoutParams(available, -2);
        layout.gravity = Gravity.CENTER_HORIZONTAL;
        scroll.addView(root, layout);
        root.addView(top);
        if (widthDp >= 720) {
            LinearLayout columns = pair(previewColumn, controls);
            LinearLayout.LayoutParams left = (LinearLayout.LayoutParams) previewColumn.getLayoutParams();
            left.weight = 1.14f;
            left.rightMargin = dp(16);
            root.addView(columns, spaced(-1, -2, 12));
        } else {
            root.addView(previewColumn, spaced(-1, -2, 10));
            root.addView(controls, spaced(-1, -2, 12));
        }
        setContentView(scroll);
    }

    private void buildNoteControls() {
        heading(controls, "笔记排版");
        templateName = prefs.getString("noteTemplateName", "默认");
        if (!"默认".equals(templateName) && !prefs.contains(TEMPLATE_PREFIX + templateName)) templateName = "默认";
        templateButton = button(templateName, false, v -> chooseTemplate());
        controls.addView(templateButton, spaced(-1, -2, 6));
        saveTemplateButton = button("保存模板", false, v -> saveTemplate());
        deleteTemplateButton = button("删除模板", false, v -> deleteTemplate());
        controls.addView(pair(saveTemplateButton, deleteTemplateButton), spaced(-1, -2, 8));
        String[] labels = {"页面宽度（mm）", "页面高度（mm）", "左边距（mm）", "右边距（mm）",
                "上边距（mm）", "下边距（mm）", "行数", "字间距（mm）", "字体大小（%）"};
        String[] values = prefs.getString("noteValues", "").split("\\|", -1);
        if (values.length != fields.length) values = DEFAULT_NOTE;
        View[] groups = new View[fields.length];
        for (int i = 0; i < groups.length; i++) {
            LinearLayout group = column();
            TextView fieldLabel = label(labels[i], 14, muted);
            EditText input = new EditText(this);
            input.setId(View.generateViewId());
            fieldLabel.setLabelFor(input.getId());
            input.setSingleLine(true);
            input.setTextColor(ink);
            input.setSelectAllOnFocus(true);
            input.setInputType(InputType.TYPE_CLASS_NUMBER | (i == 6 ? 0 : InputType.TYPE_NUMBER_FLAG_DECIMAL));
            input.setText(values[i]);
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    if (!updatingFields) invalidateNote();
                }
            });
            group.addView(fieldLabel);
            group.addView(input);
            fields[i] = input;
            groups[i] = group;
        }
        for (int i = 0; i < 8; i += 2)
            controls.addView(pair(groups[i], groups[i + 1]), spaced(-1, -2, 6));
        fontButton = button(fontLabel(), false, v -> chooseFont());
        controls.addView(pair(groups[8], fontButton), spaced(-1, -2, 6));
        editNoteButton = button("编辑内容", false, v -> editNote());
        arrangeButton = button("更新预览", true, v -> arrangeNote());
        controls.addView(pair(editNoteButton, arrangeButton), spaced(-1, -2, 10));
    }

    private String fontLabel() {
        if (selectedFonts.isEmpty()) return "字库不可用";
        String primary = fonts.get(selectedFonts.get(0));
        return "字体 · " + primary + (selectedFonts.size() == 1 ? "" : " 等 " + selectedFonts.size() + " 款");
    }

    private int defaultFont() {
        return Math.max(0, fonts.indexOf("33_kvenjoy_66"));
    }

    private List<Integer> parseFonts(String value) {
        List<Integer> selection = new ArrayList<>();
        for (String item : value.split(",")) {
            try {
                int index = Integer.parseInt(item);
                if (index >= 0 && index < fonts.size() && !selection.contains(index)) selection.add(index);
            } catch (NumberFormatException ignored) {
                // Skip obsolete or invalid saved entries.
            }
        }
        if (selection.isEmpty() && !fonts.isEmpty()) selection.add(defaultFont());
        return selection;
    }

    private String fontOptions() {
        StringBuilder value = new StringBuilder();
        for (int index : selectedFonts) {
            if (value.length() > 0) value.append(',');
            value.append(index);
        }
        return value.toString();
    }

    private void chooseFont() {
        List<Integer> selection = new ArrayList<>(selectedFonts);
        boolean[] checked = new boolean[fonts.size()];
        for (int index : selection) checked[index] = true;
        new AlertDialog.Builder(this).setTitle("选择字体 · 多选时随机混用")
                .setMultiChoiceItems(fonts.toArray(new String[0]), checked, (dialog, index, marked) -> {
                    if (marked) selection.add(index);
                    else selection.remove(Integer.valueOf(index));
                }).setNegativeButton("取消", null).setPositiveButton("确定", (dialog, which) -> {
                    if (!selection.isEmpty()) {
                        selectedFonts = selection;
                        invalidateNote();
                    }
                }).show();
    }

    private void editNote() {
        activeNoteEditor = new NoteEditor();
        activeNoteEditor.show();
    }

    private Spinner options(String[] labels, int selection, String description) {
        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            @Override public View getView(int position, View reused, ViewGroup parent) {
                TextView view = (TextView) super.getView(position, reused, parent);
                view.setTextColor(ink);
                return view;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(selection);
        spinner.setContentDescription(description);
        spinner.setMinimumHeight(dp(48));
        return spinner;
    }

    private final class NoteEditor {
        final EditText editor = new EditText(MainActivity.this);
        final EditText indent = new EditText(MainActivity.this);
        final CheckBox automatic = new CheckBox(MainActivity.this);
        final TextView feedback = label("", 13, error);
        final Spinner encoding, alignment;
        AlertDialog dialog;
        boolean reading;

        NoteEditor() {
            encoding = options(NoteFormat.ENCODINGS, java.util.Arrays.asList(NoteFormat.ENCODINGS)
                    .indexOf(noteFormat.encoding), "文件编码");
            NoteLayout.FirstLine[] alignments = NoteLayout.FirstLine.values();
            String[] labels = new String[alignments.length];
            for (int i = 0; i < labels.length; i++) labels[i] = alignments[i].label;
            alignment = options(labels, noteFormat.paragraphs.firstLine.ordinal(), "首行格式");
        }

        void show() {
            LinearLayout panel = column();
            panel.setPadding(dp(16), 0, dp(16), 0);
            panel.setBackgroundColor(surface);
            Button clear = button("清除", false, v -> editor.setText(""));
            Button paste = button("粘贴", false, v -> {
                editor.requestFocus();
                editor.onTextContextMenuItem(android.R.id.paste);
            });
            panel.addView(pair(clear, paste));
            LinearLayout encodingGroup = column();
            encodingGroup.addView(label("文件编码", 13, muted));
            encodingGroup.addView(encoding);
            panel.addView(pair(button("导入文本", false, v -> {
                if (!reading) chooseFile(OPEN_NOTE_TEXT);
            }), encodingGroup), spaced(-1, -2, 4));
            automatic.setText("自动段落");
            automatic.setTextColor(ink);
            automatic.setChecked(noteFormat.paragraphs.autoIndent);
            indent.setSingleLine();
            indent.setInputType(InputType.TYPE_CLASS_NUMBER);
            indent.setTextColor(ink);
            indent.setText(Integer.toString(noteFormat.paragraphs.indent));
            indent.setContentDescription("缩进字符数");
            indent.setEnabled(automatic.isChecked());
            automatic.setOnCheckedChangeListener((view, checked) -> indent.setEnabled(checked));
            LinearLayout indentGroup = column();
            indentGroup.addView(label("缩进（字符）", 13, muted));
            indentGroup.addView(indent);
            panel.addView(pair(automatic, indentGroup), spaced(-1, -2, 4));
            LinearLayout firstLineGroup = column();
            firstLineGroup.setPadding(dp(12), dp(8), dp(12), dp(4));
            firstLineGroup.setBackground(rounded(background, accent, 10));
            TextView firstLineLabel = label("首行格式", 13, accent);
            firstLineLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            firstLineGroup.addView(firstLineLabel);
            firstLineGroup.addView(alignment);
            panel.addView(firstLineGroup, spaced(-1, -2, 8));
            editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            editor.setHint("输入或粘贴要书写的文字");
            editor.setHintTextColor(muted);
            editor.setGravity(Gravity.TOP | Gravity.START);
            editor.setTextColor(ink);
            editor.setMinLines(5);
            editor.setMaxLines(10);
            editor.setFilters(new InputFilter[]{new InputFilter.LengthFilter(NoteLayout.TEXT_LIMIT)});
            editor.setText(noteText);
            editor.setSelection(editor.length());
            panel.addView(editor, spaced(-1, -2, 12));
            panel.addView(feedback);
            ScrollView wrapper = new ScrollView(MainActivity.this);
            wrapper.setBackgroundColor(surface);
            wrapper.addView(panel);
            dialog = new AlertDialog.Builder(MainActivity.this).setTitle("编辑内容").setView(wrapper)
                    .setNegativeButton("取消", null).setPositiveButton("确定", null).create();
            dialog.setOnDismissListener(ignored -> { if (activeNoteEditor == this) activeNoteEditor = null; });
            dialog.show();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> save());
        }

        void save() {
            if (reading) return;
            try {
                noteFormat = new NoteFormat(automatic.isChecked(), Integer.parseInt(indent.getText().toString()),
                        NoteLayout.FirstLine.values()[alignment.getSelectedItemPosition()],
                        encoding.getSelectedItem().toString());
            } catch (IllegalArgumentException e) {
                feedback.setText("缩进须为 0–20 个字符");
                return;
            }
            noteText = editor.getText().toString();
            prefs.edit().putString("noteText", noteText).apply();
            invalidateNote();
            dialog.dismiss();
        }

        void importText(Uri uri) {
            if (reading) return;
            String charset = encoding.getSelectedItem().toString();
            reading = true;
            feedback.setText("正在导入文本");
            files.execute(() -> {
                try (InputStream source = getContentResolver().openInputStream(uri)) {
                    if (source == null) throw new IOException("无法打开文本文件");
                    String text = NoteFormat.readText(source, charset);
                    post(() -> {
                        if (activeNoteEditor != this) return;
                        reading = false;
                        editor.setText(text);
                        editor.setSelection(editor.length());
                        feedback.setText("");
                    });
                } catch (Exception e) {
                    post(() -> {
                        if (activeNoteEditor != this) return;
                        reading = false;
                        feedback.setText(message(e));
                    });
                }
            });
        }
    }

    private String[] currentOptions() {
        String[] values = new String[fields.length];
        for (int i = 0; i < fields.length; i++) values[i] = fields[i].getText().toString().trim();
        return values;
    }

    private void invalidateNote() {
        draftRevision++;
        prefs.edit().putString("noteValues", String.join("|", currentOptions())).putString("noteFonts", fontOptions())
                .putString("noteFormat", noteFormat.encode()).apply();
        updateUi();
    }

    private void chooseTemplate() {
        List<String> names = new ArrayList<>();
        for (String key : prefs.getAll().keySet())
            if (key.startsWith(TEMPLATE_PREFIX)) names.add(key.substring(TEMPLATE_PREFIX.length()));
        Collections.sort(names);
        names.add(0, "默认");
        new AlertDialog.Builder(this).setTitle("选择纸张模板")
                .setSingleChoiceItems(names.toArray(new String[0]), names.indexOf(templateName), (dialog, index) -> {
                    applyTemplate(names.get(index));
                    dialog.dismiss();
                }).setNegativeButton("取消", null).show();
    }

    private void applyTemplate(String name) {
        String[] values = prefs.getString(TEMPLATE_PREFIX + name,
                String.join("|", DEFAULT_NOTE) + "|" + defaultFont()).split("\\|", -1);
        if (values.length != fields.length + 1 && values.length != fields.length + 2) return;
        updatingFields = true;
        for (int i = 0; i < fields.length; i++) fields[i].setText(values[i]);
        selectedFonts = parseFonts(values[fields.length]);
        noteFormat = values.length == fields.length + 2 ? NoteFormat.decode(values[fields.length + 1]) : NoteFormat.DEFAULT;
        updatingFields = false;
        templateName = name;
        prefs.edit().putString("noteTemplateName", name).apply();
        invalidateNote();
    }

    private void saveTemplate() {
        String[] options = currentOptions();
        try {
            NoteLayout.Settings.parse(options);
        } catch (IllegalArgumentException e) {
            status = message(e);
            updateUi();
            return;
        }
        EditText name = new EditText(this);
        name.setSingleLine();
        name.setHint("模板名称");
        if (!"默认".equals(templateName)) name.setText(templateName);
        new AlertDialog.Builder(this).setTitle("保存模板").setView(name).setNegativeButton("取消", null)
                .setPositiveButton("保存", (dialog, which) -> {
                    String value = name.getText().toString().trim();
                    if (value.isEmpty() || value.length() > 32 || "默认".equals(value)) {
                        status = "请输入有效模板名称（1–32 个字，默认模板保留）";
                    } else if (prefs.contains(TEMPLATE_PREFIX + value)) {
                        new AlertDialog.Builder(this).setTitle("覆盖同名模板？").setMessage(value)
                                .setNegativeButton("取消", null)
                                .setPositiveButton("覆盖", (confirm, action) -> storeTemplate(value, options)).show();
                    } else {
                        storeTemplate(value, options);
                    }
                    updateUi();
                }).show();
    }

    private void storeTemplate(String name, String[] options) {
        templateName = name;
        String template = String.join("|", options) + "|" + fontOptions() + "|" + noteFormat.encode();
        prefs.edit().putString(TEMPLATE_PREFIX + name, template)
                .putString("noteTemplateName", name).apply();
        status = "已保存模板 · " + name;
        updateUi();
    }

    private void deleteTemplate() {
        String selected = templateName;
        if ("默认".equals(selected)) return;
        new AlertDialog.Builder(this).setTitle("删除模板？").setMessage(selected)
                .setNegativeButton("取消", null).setPositiveButton("删除", (dialog, which) -> {
                    prefs.edit().remove(TEMPLATE_PREFIX + selected).apply();
                    applyTemplate("默认");
                }).show();
    }

    private void arrangeNote() {
        if (importing || fonts.isEmpty()) return;
        NoteLayout.Settings page;
        try {
            page = NoteLayout.Settings.parse(currentOptions());
        } catch (IllegalArgumentException e) {
            status = message(e);
            updateUi();
            return;
        }
        String content = noteText;
        NoteLayout.Paragraphs format = noteFormat.paragraphs;
        List<Integer> choices = new ArrayList<>(selectedFonts);
        long revision = draftRevision;
        String previewLabel = "笔记 · " + (choices.size() == 1 ? fonts.get(choices.get(0)) :
                choices.size() + " 款混合字体");
        importing = true;
        loadingLabel = "正在排版笔记";
        updateUi();
        files.execute(() -> {
            try {
                NoteLayout.GlyphMix mix = new NoteLayout.GlyphMix(content);
                Random random = new Random();
                FontCoverage coverage = readFontCoverage();
                for (int index : choices) {
                    try (InputStream font = getAssets().open(FontCoverage.fontAsset(index))) {
                        mix.addFont(GFont.read(font, mix.characters(), coverage.metrics(index)), random);
                    }
                }
                NoteLayout.Result result = NoteLayout.arrange(mix, page, format);
                post(() -> {
                    importing = false;
                    notePreview = result;
                    previewRevision = revision;
                    notePreviewLabel = previewLabel;
                    status = link == null ? "已更新笔记预览 · 尚未连接" : "已更新笔记预览 · 写字机已连接";
                    selectPage(0);
                    if (!plotting && activeNoteEditor == null && revision == draftRevision) showPreview();
                });
            } catch (Exception e) {
                post(() -> {
                    importing = false;
                    status = "排版失败 · " + message(e);
                    updateUi();
                });
            }
        });
    }

    private FontCoverage readFontCoverage() throws IOException {
        if (fontCoverage == null) {
            try (InputStream index = getAssets().open(FontCoverage.ASSET)) {
                fontCoverage = FontCoverage.read(index, fonts.size());
            }
        }
        return fontCoverage;
    }

    private void showMissingFonts() {
        NoteLayout.Result previewAtRequest = notePreview;
        if (importing || !showingNote || previewAtRequest == null || previewAtRequest.missing.isEmpty()) return;
        importing = true;
        loadingLabel = "正在查找补字库";
        updateUi();
        files.execute(() -> {
            try {
                List<FontCoverage.Match> matches = readFontCoverage().recommend(previewAtRequest.missing);
                post(() -> {
                    importing = false;
                    updateUi();
                    if (showingNote && notePreview == previewAtRequest) showFontMatches(previewAtRequest, matches);
                });
            } catch (IOException e) {
                post(() -> {
                    importing = false;
                    status = "查找补字库失败 · " + message(e);
                    updateUi();
                    showMissingCharacters(previewAtRequest.missing);
                });
            }
        });
    }

    private void showFontMatches(NoteLayout.Result base, List<FontCoverage.Match> matches) {
        int count = characterCount(base.missing);
        if (matches.isEmpty()) {
            new AlertDialog.Builder(this).setTitle("缺字清单")
                    .setMessage("内置字库找不到以下字符，书写时会留空。\n\n" + base.missing)
                    .setPositiveButton("关闭", null).show();
            return;
        }
        String[] labels = new String[matches.size()];
        for (int i = 0; i < labels.length; i++) {
            FontCoverage.Match match = matches.get(i);
            String summary = match.count == count ? "可补齐 " + count + " 个" : "可补 " + match.count + " / " + count;
            labels[i] = (i == 0 ? "推荐 · " : "") + fonts.get(match.fontIndex) + "\n" + summary +
                    " · " + abbreviated(match.characters, 16);
        }
        new AlertDialog.Builder(this).setTitle("补字库 · 缺 " + count + " 个字符")
                .setItems(labels, (dialog, index) -> confirmSupplement(base, matches.get(index)))
                .setNeutralButton("查看缺字", (dialog, which) -> showMissingCharacters(base.missing))
                .setNegativeButton("关闭", null).show();
    }

    private void showMissingCharacters(String missing) {
        new AlertDialog.Builder(this).setTitle("缺字清单 · " + characterCount(missing) + " 个字符")
                .setMessage(missing).setPositiveButton("关闭", null).show();
    }

    private void confirmSupplement(NoteLayout.Result base, FontCoverage.Match match) {
        new AlertDialog.Builder(this).setTitle(fonts.get(match.fontIndex))
                .setMessage("为以下 " + match.count + " 个缺字补笔画，再按当前纸张重新排版。\n\n" + match.characters)
                .setNegativeButton("取消", null)
                .setPositiveButton("仅补缺字", (dialog, which) -> supplementPreview(base, match)).show();
    }

    private void supplementPreview(NoteLayout.Result base, FontCoverage.Match match) {
        if (importing || !showingNote || notePreview != base) return;
        importing = true;
        loadingLabel = "正在补当前预览的缺字";
        updateUi();
        files.execute(() -> {
            try (InputStream font = getAssets().open(FontCoverage.fontAsset(match.fontIndex))) {
                GFont.Metrics metrics = readFontCoverage().metrics(match.fontIndex);
                NoteLayout.Result result = base.supplement(GFont.read(font, NoteLayout.characters(match.characters), metrics));
                post(() -> {
                    importing = false;
                    if (!showingNote || notePreview != base) {
                        updateUi();
                        return;
                    }
                    notePreview = result;
                    if (result == base) status = "所选字库未补上这些字符";
                    else if (result.missing.isEmpty()) status = "当前预览的缺字已补齐";
                    else status = "已应用补字 · 仍缺 " + characterCount(result.missing) + " 个字符";
                    selectPage(Math.min(notePage, result.pages.size() - 1));
                });
            } catch (IOException e) {
                post(() -> {
                    importing = false;
                    status = "补字失败 · " + message(e);
                    updateUi();
                });
            }
        });
    }

    private static int characterCount(String text) { return text.codePointCount(0, text.length()); }

    private static String abbreviated(String text, int limit) {
        return characterCount(text) <= limit ? text : text.substring(0, text.offsetByCodePoints(0, limit)) + "…";
    }

    private void selectPage(int index) {
        if (notePreview == null || index < 0 || index >= notePreview.pages.size()) return;
        showingNote = true;
        notePage = index;
        writing = notePreview.pages.get(notePage);
        fileLabel = notePreviewLabel;
        resetIdleStats();
        updateUi();
    }

    private void clearJob() {
        showingNote = false;
        notePreview = null;
        writing = null;
        fileLabel = "还没有打开写字任务";
        resetIdleStats();
        updateUi();
    }

    private void showPreview() {
        scroll.post(() -> {
            int[] origin = new int[2], position = new int[2];
            scroll.getLocationInWindow(origin);
            previewColumn.getLocationInWindow(position);
            scroll.smoothScrollTo(0, Math.max(0, scroll.getScrollY() + position[1] - origin[1] - dp(12)));
        });
    }

    private void openZoomPreview() {
        if (writing == null && !showingNote) return;
        Dialog zoomDialog = new Dialog(this, android.R.style.Theme_Material_Light_NoActionBar);
        LinearLayout panel = column();
        panel.setPadding(dp(16), dp(8), dp(16), dp(12));
        panel.setBackgroundColor(background);
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView caption = label(showingNote ? "第 " + (notePage + 1) + " 页预览" : "写字预览", 20, ink);
        caption.setAccessibilityHeading(true);
        header.addView(caption, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(button("关闭", false, v -> zoomDialog.dismiss()));
        panel.addView(header);

        SheetPreview sheet = new SheetPreview(true);
        sheet.setPage(writing, showingNote ? notePreview.paper : null);
        LinearLayout.LayoutParams sheetParams = new LinearLayout.LayoutParams(-1, 0, 1);
        sheetParams.topMargin = dp(8);
        panel.addView(sheet, sheetParams);

        LinearLayout tools = new LinearLayout(this);
        Button smaller = button("缩小", false, v -> sheet.zoomBy(0.8f));
        Button fit = button("适合屏幕", false, v -> sheet.resetZoom());
        Button larger = button("放大", false, v -> sheet.zoomBy(1.25f));
        for (Button action : new Button[]{smaller, fit, larger}) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
            if (action != larger) params.rightMargin = dp(8);
            tools.addView(action, params);
        }
        panel.addView(tools, spaced(-1, -2, 8));
        sheet.onZoomChange = () -> {
            smaller.setEnabled(sheet.viewport.zoom() > 1);
            fit.setEnabled(sheet.viewport.zoom() > 1);
            larger.setEnabled(sheet.viewport.zoom() < PaperViewport.MAX_ZOOM);
        };
        sheet.onZoomChange.run();
        zoomDialog.setContentView(panel);
        zoomDialog.show();
        zoomDialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        zoomDialog.getWindow().setStatusBarColor(background);
        zoomDialog.getWindow().setNavigationBarColor(background);
        if (Color.luminance(background) > 0.5) zoomDialog.getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }

    private void chooseFile(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            choosingFile = true;
            startActivityForResult(intent, request);
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            choosingFile = false;
            if (request == OPEN_NOTE_TEXT && activeNoteEditor != null) {
                activeNoteEditor.feedback.setText("找不到系统文件选择器");
            } else {
                status = "找不到系统文件选择器";
                updateUi();
            }
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent intent) {
        super.onActivityResult(request, result, intent);
        if (request == OPEN_WRITING || request == OPEN_NOTE_TEXT) choosingFile = false;
        if (result != RESULT_OK || intent == null || intent.getData() == null) return;
        if (request == OPEN_WRITING) load(intent.getData());
        if (request == OPEN_NOTE_TEXT && activeNoteEditor != null) activeNoteEditor.importText(intent.getData());
    }

    private void load(Uri uri) {
        if (importing) return;
        importing = true;
        loadingLabel = "正在读取 G-code";
        updateUi();
        files.execute(() -> {
            try (InputStream raw = getContentResolver().openInputStream(uri)) {
                if (raw == null) throw new IOException("无法打开文件");
                WritingJob result = WritingJob.read(limited(raw));
                String name = displayName(uri);
                post(() -> {
                    writing = result;
                    showingNote = false;
                    fileLabel = name;
                    importing = false;
                    status = link == null ? "已打开 G-code · 尚未连接" : "已打开 G-code · 写字机已连接";
                    resetIdleStats();
                    updateUi();
                });
            } catch (Exception e) {
                post(() -> {
                    importing = false;
                    status = "导入失败 · " + message(e);
                    updateUi();
                });
            }
        });
    }

    private InputStream limited(InputStream source) {
        return new FilterInputStream(source) {
            int used;
            private void count(int n) throws IOException {
                if (n > 0 && (used += n) > FILE_LIMIT) throw new IOException("写字文件超过 1 MB");
            }
            @Override public int read() throws IOException {
                int result = super.read();
                count(result == -1 ? 0 : 1);
                return result;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int result = super.read(b, off, len);
                count(result);
                return result;
            }
        };
    }

    private String displayName(Uri uri) {
        try (Cursor rows = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (rows != null && rows.moveToFirst() && !rows.isNull(0)) return rows.getString(0);
        } catch (RuntimeException ignored) {
            // Some providers supply a stream without metadata.
        }
        return "导入的写字文件";
    }

    private void connect() {
        UsbDevice selected = null;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (device.getVendorId() != 0x1a86 || device.getProductId() != 0x7523) continue;
            if (selected != null) {
                status = "检测到多个 CH340，请只连接写字机";
                updateUi();
                return;
            }
            selected = device;
        }
        if (selected == null) {
            status = "找不到写字机，请检查 OTG 和 USB 线";
            rememberFailure(status);
            updateUi();
            return;
        }
        busy = true;
        diagnostics.add("连接写字机 · CH340");
        status = "正在连接写字机";
        updateUi();
        if (usb.hasPermission(selected)) {
            open(selected);
        } else {
            pendingDevice = selected;
            PendingIntent permission = PendingIntent.getBroadcast(this, 0,
                    new Intent(USB_PERMISSION).setPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE);
            try {
                usb.requestPermission(selected, permission);
            } catch (RuntimeException e) {
                pendingDevice = null;
                busy = false;
                status = "USB 访问失败 · " + message(e);
                updateUi();
            }
        }
    }

    private void open(UsbDevice selected) {
        linkedDevice = selected;
        serial.execute(() -> {
            GrblLink candidate = null;
            try {
                UsbSerialDriver driver = UsbSerialProber.getDefaultProber().probeDevice(selected);
                if (driver == null || driver.getPorts().isEmpty()) throw new IOException("没有可用的 CH340 串口");
                UsbDeviceConnection connection = usb.openDevice(selected);
                if (connection == null) throw new IOException("打开 USB 失败，请退出其他串口工具");
                candidate = new GrblLink(driver.getPorts().get(0), connection, diagnostics);
                GrblLink.Connection opened = candidate.open();
                if (!alive) {
                    candidate.close();
                    return;
                }
                link = candidate;
                post(() -> {
                    busy = false;
                    if (!devicePresent()) {
                        disconnect("USB 已拔出");
                        return;
                    }
                    applyControllerState(opened);
                    updateUi();
                });
            } catch (Exception e) {
                if (candidate != null) candidate.close();
                post(() -> {
                    busy = false;
                    linkedDevice = null;
                    status = "连接失败 · " + message(e);
                    rememberFailure(status);
                    updateUi();
                });
            }
        });
    }

    private void disconnect(String reason) {
        GrblLink old = link;
        link = null;
        linkedDevice = null;
        busy = false;
        controllerReady = false;
        canClearController = false;
        controllerNotice = "";
        status = reason;
        updateUi();
        if (old != null) serial.execute(old::close);
    }

    private boolean devicePresent() {
        return linkedDevice != null && usb.getDeviceList().containsKey(linkedDevice.getDeviceName());
    }

    private void applyControllerState(GrblLink.Connection state) {
        controllerReady = state.ready();
        canClearController = state.canClear;
        status = controllerReady ? "已连接 · GRBL " + state.version + " · 115200" : "USB 已连接";
        if (controllerReady || !state.notice.isEmpty()) controllerNotice = state.notice;
        else controllerNotice = "控制板状态：" + state.state +
                (canClearController ? "。清除旧任务后可以重新书写。" : "。恢复空闲后可重新检查状态。");
    }

    private void recoverController() {
        GrblLink connected = link;
        if (connected == null || controllerReady || plotting || busy) return;
        boolean discard = canClearController;
        busy = true;
        status = discard ? "正在清除旧任务" : "正在读取控制板状态";
        updateUi();
        serial.execute(() -> {
            try {
                GrblLink.Connection state = discard ? connected.clearOldJob() : connected.checkConnection();
                post(() -> {
                    if (link != connected) return;
                    busy = false;
                    if (!devicePresent()) {
                        disconnect("USB 已拔出");
                        return;
                    }
                    applyControllerState(state);
                    if (discard && state.ready()) status = "旧任务已清除 · 请确认笔尖位置后开始书写";
                    updateUi();
                });
            } catch (Exception e) {
                post(() -> {
                    if (link != connected) return;
                    busy = false;
                    if (!devicePresent()) {
                        disconnect("USB 已拔出");
                        return;
                    }
                    status = "USB 已连接";
                    controllerNotice = (discard ? "清除失败 · " : "状态读取失败 · ") + message(e);
                    rememberFailure(controllerNotice);
                    updateUi();
                });
            }
        });
    }

    private void confirmWriting() {
        WritingJob job = writing;
        if (job == null || link == null || !controllerReady || plotting || busy) return;
        String description = fileLabel + (showingNote ? " · 第 " + (notePage + 1) + " 页" : "");
        String instruction = showingNote && draftRevision != previewRevision
                ? "这次会书写当前预览。要写刚改的内容，请先点「更新预览」。"
                : "请将抬起的笔尖对准纸面左上角。写完会抬笔返回本次起点。";
        if (showingNote && !notePreview.missing.isEmpty()) instruction += "\n本篇缺字的位置会留空。";
        new AlertDialog.Builder(this).setTitle("开始书写？")
                .setMessage(description + "\n\n" + instruction)
                .setNegativeButton("取消", null)
                .setPositiveButton("开始", (d, which) -> runWriting(job, description)).show();
    }

    private void runWriting(WritingJob job, String description) {
        GrblLink connected = link;
        if (connected == null || !controllerReady || plotting || busy) return;
        resetRunStats(job);
        plotting = true;
        paused = false;
        stopping = false;
        runningLabel = description;
        runStatus = "正在书写";
        startedAt = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateUi();
        clock.post(ticker);
        serial.execute(() -> {
            try {
                int[] lastPercent = {-1};
                connected.write(job, false, (done, total) -> {
                    int value = Math.min(99, (int) (done * 100L / total));
                    if (value == lastPercent[0] && done != total) return;
                    lastPercent[0] = value;
                    post(() -> {
                        acceptedPercent = value;
                        if (done == total && !paused && !stopping) {
                            runStatus = "正在等待机器回到起点";
                            updateUi();
                        } else updateRunStats();
                    });
                });
                post(() -> {
                    finishPlot();
                    acceptedPercent = 100;
                    runStatus = "书写完成 · 已回到本次起点";
                    updateUi();
                });
            } catch (GrblLink.Preflight e) {
                GrblLink.Connection state;
                try {
                    state = connected.checkConnection();
                } catch (Exception ignored) {
                    state = null;
                }
                GrblLink.Connection next = state;
                post(() -> {
                    finishPlot();
                    if (!devicePresent()) {
                        disconnect("USB 已拔出");
                        return;
                    }
                    if (next != null) applyControllerState(next);
                    else {
                        controllerReady = false;
                        canClearController = false;
                        controllerNotice = "未确认机器空闲，请检查状态。";
                    }
                    runStatus = message(e);
                    updateUi();
                });
            } catch (Exception e) {
                if (e instanceof GrblLink.Stopped && connected.terminateRequested()) {
                    try {
                        GrblLink.Termination result = connected.terminateWriting();
                        post(() -> {
                            finishPlot();
                            if (!devicePresent()) {
                                disconnect("任务已中断 · USB 已拔出");
                                return;
                            }
                            applyControllerState(result.connection);
                            runStatus = result.message;
                            updateUi();
                        });
                        return;
                    } catch (Exception terminationError) {
                        handleWritingFailure(connected, "终止未完成 · " + message(terminationError));
                        return;
                    }
                }
                handleWritingFailure(connected, e instanceof GrblLink.Stopped ? "书写已中断" :
                        "书写中断 · " + message(e));
            }
        });
    }

    private void handleWritingFailure(GrblLink connected, String reason) {
        boolean queued = connected.mayHaveQueuedMotion();
        connected.holdWriting();
        post(() -> {
            finishPlot();
            runStatus = reason;
            rememberFailure(reason);
            if (connected.aborted() || !devicePresent()) {
                disconnect(reason + (devicePresent() ? " · 已断开连接" : " · USB 已拔出"));
                return;
            }
            controllerReady = false;
            canClearController = queued;
            controllerNotice = queued ? "请确认笔尖位置，并清除旧任务后再开始。" : "请确认笔尖位置并检查写字机状态。";
            status = "USB 已连接";
            updateUi();
        });
    }

    private void rememberFailure(String reason) {
        diagnostics.add(reason);
        prefs.edit().putString("lastFailure", diagnostics.snapshot()).apply();
    }

    private void showLog() {
        String now = diagnostics.snapshot();
        String previous = prefs.getString("lastFailure", "");
        String value = now.isEmpty() ? previous : now;
        if (!previous.isEmpty() && !now.contains(previous)) value = previous + "\n\n" + now;
        String report = value.isEmpty() ? "还没有运行记录" : value;
        new AlertDialog.Builder(this).setTitle("连接与运行记录").setMessage(report)
                .setNegativeButton("关闭", null)
                .setPositiveButton("复制记录", (d, which) -> {
                    ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    clipboard.setPrimaryClip(ClipData.newPlainText("写字机运行记录", report));
                }).show();
    }

    private void stop() {
        if (!plotting || link == null || stopping) return;
        stopping = true;
        runStatus = "正在终止 · 等待机器停稳";
        link.requestStop();
        updateUi();
    }

    private void togglePause() {
        if (!plotting || link == null || stopping) return;
        paused = !paused;
        link.requestPause(paused);
        runStatus = paused ? "已请求暂停" : "继续当前任务";
        updateUi();
    }

    private void resetIdleStats() {
        if (plotting) return;
        runningLabel = "";
        runStatus = "";
        resetRunStats(writing);
    }

    private void resetRunStats(WritingJob job) {
        estimatedSeconds = job == null ? 0 : job.estimateSeconds();
        acceptedPercent = 0;
        startedAt = 0;
        finishedAfter = 0;
    }

    private void updateRunStats() {
        long used = plotting ? (SystemClock.elapsedRealtime() - startedAt) / 1000 : finishedAfter;
        timing.setText("预计时间  " + formatTime(estimatedSeconds) + "    已用时间  " + formatTime(used));
        progress.setProgress(acceptedPercent);
        percent.setText(acceptedPercent + "%");
    }

    private static String formatTime(long seconds) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    private void finishPlot() {
        finishedAfter = (SystemClock.elapsedRealtime() - startedAt) / 1000;
        plotting = false;
        paused = false;
        stopping = false;
        if (link != null) link.clearUserRequests();
        clock.removeCallbacks(ticker);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override protected void onStop() {
        super.onStop();
        if (plotting && !choosingFile && link != null) link.requestAbort();
    }

    @Override protected void onDestroy() {
        alive = false;
        clock.removeCallbacks(ticker);
        unregisterReceiver(usbEvents);
        if (link != null) link.requestAbort();
        serial.execute(() -> { if (link != null) link.close(); });
        serial.shutdown();
        files.shutdownNow();
        super.onDestroy();
    }

    private void updateUi() {
        if (timing == null) return;
        statusView.setText(importing ? loadingLabel : status);
        filename.setText(fileLabel);
        connectButton.setText(link == null ? "连接写字机" : "断开连接");
        connectButton.setEnabled(!busy && !plotting);
        boolean showRecovery = link != null && !controllerReady;
        controllerView.setText(controllerNotice);
        controllerView.setVisibility(showRecovery ? View.VISIBLE : View.GONE);
        recoveryButton.setText(canClearController ? "清除旧任务" : "检查写字机状态");
        recoveryButton.setVisibility(showRecovery ? View.VISIBLE : View.GONE);
        recoveryButton.setEnabled(showRecovery && !busy && !plotting);
        importButton.setEnabled(!importing);
        clearButton.setEnabled(!importing && (writing != null || showingNote));
        boolean canPreview = writing != null || showingNote;
        previewButton.setEnabled(canPreview);
        zoomButton.setEnabled(canPreview);
        arrangeButton.setEnabled(!importing && !fonts.isEmpty());
        fontButton.setEnabled(!fonts.isEmpty());
        fontButton.setText(fontLabel());
        templateButton.setText("模板 · " + templateName);
        deleteTemplateButton.setEnabled(!"默认".equals(templateName));
        boolean paged = showingNote && notePreview != null;
        pagination.setVisibility(paged ? View.VISIBLE : View.GONE);
        pageNumber.setText(paged ? (notePage + 1) + " / " + notePreview.pages.size() : "");
        previousPage.setEnabled(paged && notePage > 0);
        nextPage.setEnabled(paged && notePage + 1 < notePreview.pages.size());
        boolean canWrite = link != null && controllerReady && writing != null && !busy && !plotting;
        startButton.setEnabled(canWrite);
        stopButton.setEnabled(plotting && !stopping);
        pauseButton.setEnabled(stopButton.isEnabled());
        pauseButton.setText(paused ? "继续" : "暂停");
        jobStatus.setText(runningLabel.isEmpty() ? runStatus : runStatus + "\n" + runningLabel);
        jobStatus.setVisibility(runStatus.isEmpty() ? View.GONE : View.VISIBLE);
        updateRunStats();
        if (paged) {
            dimensions.setText(String.format(Locale.CHINA, "纸张 %.1f × %.1f mm · 行高 %.2f mm · %d 笔",
                    notePreview.paper.width, notePreview.paper.height, notePreview.paper.rowHeight,
                    writing == null ? 0 : writing.strokes.size()));
        } else dimensions.setText(writing == null ? "编辑笔记或打开已排好的 G-code" :
                String.format(Locale.CHINA, "起点至最远处 %.1f × %.1f mm · %d 笔 · 虚线为抬笔移动",
                        writing.width, writing.height, writing.strokes.size()));
        draftNotice.setVisibility(draftRevision != previewRevision && (showingNote || writing == null)
                ? View.VISIBLE : View.GONE);
        if (paged && !notePreview.missing.isEmpty()) {
            String missing = notePreview.missing;
            missingNotice.setText("缺 " + characterCount(missing) + " 个字符 · 点此找补字库\n" + abbreviated(missing, 16));
            missingNotice.setEnabled(!importing);
            missingNotice.setVisibility(View.VISIBLE);
        } else missingNotice.setVisibility(View.GONE);
        preview.setPage(writing, paged ? notePreview.paper : null);
    }

    private void post(Runnable action) {
        runOnUiThread(() -> { if (alive) action.run(); });
    }

    private static String message(Exception error) {
        String value = error.getMessage();
        if (value == null || value.isEmpty()) return "操作未完成";
        return value.length() > 135 ? value.substring(0, 135) : value;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout pair(View left, View right) {
        LinearLayout row = new LinearLayout(this);
        row.setBaselineAligned(false);
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, -2, 1);
        first.rightMargin = dp(8);
        row.addView(left, first);
        row.addView(right, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    private LinearLayout.LayoutParams spaced(int w, int h, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(w, h);
        params.topMargin = dp(margin);
        return params;
    }

    private TextView label(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private void heading(LinearLayout parent, String text) {
        TextView view = label(text, 21, ink);
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setAccessibilityHeading(true);
        parent.addView(view, spaced(-1, -2, 12));
    }

    private Button button(String title, boolean primary, View.OnClickListener click) {
        Button button = new Button(this);
        button.setText(title);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(12), dp(7), dp(12), dp(7));
        button.setStateListAnimator(null);
        int[][] states = {{-android.R.attr.state_enabled}, {}};
        button.setTextColor(new ColorStateList(states, new int[]{muted, primary ? onAccent : accent}));
        android.graphics.drawable.StateListDrawable box = new android.graphics.drawable.StateListDrawable();
        box.addState(states[0], rounded(background, border, 12));
        box.addState(states[1], rounded(primary ? accent : surface, primary ? accent : border, 12));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x33000000 : 0x24186145),
                box, rounded(Color.WHITE, Color.WHITE, 12)));
        button.setOnClickListener(click);
        return button;
    }

    private GradientDrawable rounded(int fill, int stroke, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        shape.setStroke(dp(1), stroke);
        return shape;
    }

    private final class SheetPreview extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final PaperViewport viewport = new PaperViewport();
        private final boolean interactive;
        private final ScaleGestureDetector pinch;
        private final GestureDetector gestures;
        private final Path inkPath = new Path(), travelPath = new Path();
        private float[] dots = new float[0];
        private WritingJob job;
        private NoteLayout.Settings page;
        private float paperWidth = 145, paperHeight = 180;
        private Runnable onZoomChange;

        SheetPreview(boolean interactive) {
            super(MainActivity.this);
            this.interactive = interactive;
            setBackground(rounded(surface, border, 14));
            setContentDescription(interactive ? "纸面预览。双指缩放，单指拖动，双击恢复或放大" : "纸面预览");
            if (interactive) {
                pinch = new ScaleGestureDetector(MainActivity.this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(ScaleGestureDetector detector) {
                        viewport.zoomBy(detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
                        zoomChanged();
                        return true;
                    }
                });
                pinch.setQuickScaleEnabled(false);
                gestures = new GestureDetector(MainActivity.this, new GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDown(MotionEvent event) { return true; }

                    @Override public boolean onScroll(MotionEvent start, MotionEvent current,
                                                      float distanceX, float distanceY) {
                        if (!pinch.isInProgress() && current.getPointerCount() == 1) {
                            viewport.pan(-distanceX, -distanceY);
                            invalidate();
                        }
                        return true;
                    }

                    @Override public boolean onDoubleTap(MotionEvent event) {
                        if (viewport.zoom() > 1) viewport.reset();
                        else viewport.zoomBy(2, event.getX(), event.getY());
                        zoomChanged();
                        return true;
                    }
                });
            } else {
                pinch = null;
                gestures = null;
            }
        }

        void setPage(WritingJob next, NoteLayout.Settings paper) {
            if (job == next && page == paper) return;
            job = next;
            page = paper;
            paperWidth = paper != null ? (float) paper.width : next == null ? 145 : (float) Math.max(1, next.width);
            paperHeight = paper != null ? (float) paper.height : next == null ? 180 : (float) Math.max(1, next.height);
            rebuildPaths();
            viewport.reset();
            resizeViewport();
            if (!interactive) requestLayout();
            zoomChanged();
        }

        private void rebuildPaths() {
            inkPath.reset();
            travelPath.reset();
            dots = new float[0];
            if (job == null) return;
            List<PlotJob.Point> singlePoints = new ArrayList<>();
            float x = 0, y = 0;
            for (List<PlotJob.Point> stroke : job.strokes) {
                PlotJob.Point start = stroke.get(0);
                if (page == null) {
                    travelPath.moveTo(x, y);
                    travelPath.lineTo((float) start.x, (float) start.y);
                }
                if (stroke.size() == 1) singlePoints.add(start);
                inkPath.moveTo((float) start.x, (float) start.y);
                for (int i = 1; i < stroke.size(); i++) {
                    PlotJob.Point point = stroke.get(i);
                    inkPath.lineTo((float) point.x, (float) point.y);
                }
                PlotJob.Point end = stroke.get(stroke.size() - 1);
                x = (float) end.x;
                y = (float) end.y;
            }
            if (page == null) {
                travelPath.moveTo(x, y);
                travelPath.lineTo(0, 0);
            }
            dots = new float[2 * singlePoints.size()];
            for (int i = 0; i < singlePoints.size(); i++) {
                dots[2 * i] = (float) singlePoints.get(i).x;
                dots[2 * i + 1] = (float) singlePoints.get(i).y;
            }
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            if (interactive) {
                super.onMeasure(widthSpec, heightSpec);
                return;
            }
            int width = MeasureSpec.getSize(widthSpec);
            int screenHeight = getResources().getConfiguration().screenHeightDp;
            int heightLimit = dp(Math.max(280, Math.min(640, (int) (screenHeight * 0.78f))));
            int desired = job == null && page == null ? dp(200)
                    : Math.max(dp(240), Math.round((width - dp(32)) * paperHeight / paperWidth) + dp(32));
            setMeasuredDimension(resolveSize(width, widthSpec), resolveSize(Math.min(desired, heightLimit), heightSpec));
        }

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            resizeViewport();
        }

        private void resizeViewport() {
            viewport.resize(getWidth(), getHeight(), paperWidth, paperHeight, dp(16));
        }

        void zoomBy(float factor) {
            viewport.zoomBy(factor, getWidth() / 2f, getHeight() / 2f);
            zoomChanged();
        }

        void resetZoom() {
            viewport.reset();
            zoomChanged();
        }

        private void zoomChanged() {
            if (onZoomChange != null) onZoomChange.run();
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!interactive) return super.onTouchEvent(event);
            pinch.onTouchEvent(event);
            gestures.onTouchEvent(event);
            return true;
        }

        @Override public void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (job == null && page == null) {
                paint.setColor(muted);
                paint.setStyle(Paint.Style.FILL);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(dp(15));
                canvas.drawText("编辑笔记后更新预览，或打开 G-code", getWidth() / 2f, getHeight() / 2f, paint);
                return;
            }
            float scale = viewport.scale();
            canvas.save();
            canvas.translate(viewport.left(), viewport.top());
            canvas.scale(scale, scale);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(PAPER);
            canvas.drawRect(0, 0, paperWidth, paperHeight, paint);
            paint.setColor(0xff8b9b91);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1) / scale);
            canvas.drawRect(0, 0, paperWidth, paperHeight, paint);
            canvas.save();
            canvas.clipRect(0, 0, paperWidth, paperHeight);
            paint.setColor(0xffdedbd0);
            if (page != null) {
                float left = (float) page.left, right = paperWidth - (float) page.right;
                float top = (float) page.top, bottom = paperHeight - (float) page.bottom;
                for (int row = 1; row < page.rows; row++) {
                    float y = top + (float) (row * page.rowHeight);
                    canvas.drawLine(left, y, right, y, paint);
                }
                canvas.drawRect(left, top, right, bottom, paint);
            } else {
                for (int tick = 10; tick < paperWidth; tick += 10) canvas.drawLine(tick, 0, tick, paperHeight, paint);
                for (int tick = 10; tick < paperHeight; tick += 10) canvas.drawLine(0, tick, paperWidth, tick, paint);
            }
            if (job != null) {
                if (page == null) {
                    paint.setColor(0xff8c7550);
                    float dash = dp(4) / scale;
                    paint.setPathEffect(new android.graphics.DashPathEffect(new float[]{dash, dash}, 0));
                    canvas.drawPath(travelPath, paint);
                    paint.setPathEffect(null);
                }
                float inkWidth = Math.max(0.65f, Math.min(0.3f * scale,
                        0.65f * getResources().getDisplayMetrics().density));
                paint.setColor(0xff163c2e);
                paint.setStrokeWidth(inkWidth / scale);
                paint.setStrokeCap(Paint.Cap.ROUND);
                canvas.drawPath(inkPath, paint);
                if (dots.length > 0) canvas.drawPoints(dots, paint);
            }
            canvas.restore();
            paint.setColor(GOLD);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(0, 0, dp(4) / scale, paint);
            canvas.restore();
        }
    }
}
