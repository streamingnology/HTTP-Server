package com.streamingnology.httpserver;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Environment;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Modern Material 3 Bottom Sheet directory picker with quick-access chips,
 * clickable breadcrumbs, item counts, and in-place folder creation.
 */
public class FolderPickerBottomSheet extends BottomSheetDialogFragment {

  public static final String REQUEST_KEY = "folder_picker_result";
  public static final String RESULT_PATH = "selected_path";
  private static final String ARG_INITIAL_PATH = "initial_path";

  private File storageRoot;
  private File currentDir;

  private ChipGroup chipGroupShortcuts;
  private HorizontalScrollView breadcrumbScroll;
  private LinearLayout breadcrumbContainer;
  private RecyclerView recyclerView;
  private View emptyFolderView;
  private TextView tvSelectedPath;
  private FolderAdapter adapter;

  private final List<FolderItem> items = new ArrayList<>();
  private final Map<String, File> shortcuts = new LinkedHashMap<>();

  public static FolderPickerBottomSheet newInstance(String initialPath) {
    FolderPickerBottomSheet sheet = new FolderPickerBottomSheet();
    Bundle args = new Bundle();
    args.putString(ARG_INITIAL_PATH, initialPath);
    sheet.setArguments(args);
    return sheet;
  }

  @NonNull
  @Override
  public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
    BottomSheetDialog dialog = (BottomSheetDialog) super.onCreateDialog(savedInstanceState);
    dialog.setOnShowListener(
        dialogInterface -> {
          FrameLayout bottomSheet =
              dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
          if (bottomSheet != null) {
            int targetHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.86f);
            ViewGroup.LayoutParams lp = bottomSheet.getLayoutParams();
            lp.height = targetHeight;
            bottomSheet.setLayoutParams(lp);

            BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(bottomSheet);
            behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
            behavior.setSkipCollapsed(true);
            behavior.setDraggable(true);
          }
        });
    return dialog;
  }

  @Nullable
  @Override
  public View onCreateView(
      @NonNull LayoutInflater inflater,
      @Nullable ViewGroup container,
      @Nullable Bundle savedInstanceState) {
    return inflater.inflate(R.layout.dialog_folder_picker, container, false);
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);

    storageRoot = Environment.getExternalStorageDirectory();
    String initial =
        savedInstanceState != null
            ? savedInstanceState.getString(ARG_INITIAL_PATH)
            : (getArguments() != null ? getArguments().getString(ARG_INITIAL_PATH) : null);

    File start = (initial != null && !initial.isEmpty()) ? new File(initial) : storageRoot;
    if (!start.exists() || !start.isDirectory()) {
      start = storageRoot;
    }
    currentDir = start;

    chipGroupShortcuts = view.findViewById(R.id.chip_group_shortcuts);
    breadcrumbScroll = view.findViewById(R.id.breadcrumb_scroll);
    breadcrumbContainer = view.findViewById(R.id.breadcrumb_container);
    recyclerView = view.findViewById(R.id.rv_folders);
    emptyFolderView = view.findViewById(R.id.empty_folder_view);
    tvSelectedPath = view.findViewById(R.id.tv_selected_path);

    View bottomBar = view.findViewById(R.id.picker_bottom_bar);
    int baseBottomPadding = bottomBar.getPaddingBottom();
    ViewCompat.setOnApplyWindowInsetsListener(
        bottomBar,
        (v, insets) -> {
          Insets navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
          v.setPadding(
              v.getPaddingLeft(),
              v.getPaddingTop(),
              v.getPaddingRight(),
              baseBottomPadding + navBars.bottom);
          return insets;
        });

    adapter =
        new FolderAdapter(
            items,
            item -> {
              if (item.file != null && item.file.isDirectory()) {
                navigateTo(item.file);
              }
            });
    recyclerView.setLayoutManager(new LinearLayoutManager(requireContext()));
    recyclerView.setAdapter(adapter);

    view.findViewById(R.id.btn_close_picker).setOnClickListener(v -> dismiss());
    view.findViewById(R.id.btn_new_folder).setOnClickListener(v -> showCreateFolderDialog());
    view.findViewById(R.id.btn_confirm_folder)
        .setOnClickListener(
            v -> {
              Bundle result = new Bundle();
              result.putString(RESULT_PATH, currentDir.getAbsolutePath());
              getParentFragmentManager().setFragmentResult(REQUEST_KEY, result);
              dismiss();
            });

    setupQuickShortcuts();
    navigateTo(currentDir);
  }

  @Override
  public void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    if (currentDir != null) {
      outState.putString(ARG_INITIAL_PATH, currentDir.getAbsolutePath());
    }
  }

  private void setupQuickShortcuts() {
    shortcuts.clear();
    shortcuts.put(getString(R.string.storage_root_label), storageRoot);
    addShortcutIfExists("Download", Environment.DIRECTORY_DOWNLOADS);
    addShortcutIfExists("Documents", Environment.DIRECTORY_DOCUMENTS);
    addShortcutIfExists("Pictures", Environment.DIRECTORY_PICTURES);
    addShortcutIfExists("Movies", Environment.DIRECTORY_MOVIES);
    addShortcutIfExists("Music", Environment.DIRECTORY_MUSIC);
    addShortcutIfExists("DCIM", Environment.DIRECTORY_DCIM);

    chipGroupShortcuts.removeAllViews();
    for (Map.Entry<String, File> entry : shortcuts.entrySet()) {
      final File targetDir = entry.getValue();
      Chip chip = new Chip(requireContext());
      chip.setText(entry.getKey());
      chip.setCheckable(true);
      chip.setClickable(true);
      chip.setChipCornerRadius(dp(12));
      chip.setTag(targetDir.getAbsolutePath());
      chip.setOnClickListener(v -> navigateTo(targetDir));
      chipGroupShortcuts.addView(chip);
    }
  }

  private void addShortcutIfExists(String label, String envType) {
    File dir = Environment.getExternalStoragePublicDirectory(envType);
    if (dir != null && dir.exists() && dir.isDirectory()) {
      shortcuts.put(label, dir);
    }
  }

  private void navigateTo(File dir) {
    currentDir = dir;
    tvSelectedPath.setText(currentDir.getAbsolutePath());
    updateShortcutSelection();
    updateBreadcrumbs();
    loadSubfolders();
  }

  private void updateShortcutSelection() {
    String currentPath = currentDir.getAbsolutePath();
    for (int i = 0; i < chipGroupShortcuts.getChildCount(); i++) {
      View child = chipGroupShortcuts.getChildAt(i);
      if (child instanceof Chip) {
        Chip chip = (Chip) child;
        String tagPath = (String) chip.getTag();
        chip.setChecked(currentPath.equals(tagPath));
      }
    }
  }

  private void updateBreadcrumbs() {
    breadcrumbContainer.removeAllViews();
    Context ctx = requireContext();
    String rootPath = storageRoot.getAbsolutePath();
    String curPath = currentDir.getAbsolutePath();

    List<File> crumbs = new ArrayList<>();
    List<String> labels = new ArrayList<>();

    if (curPath.equals(rootPath) || curPath.startsWith(rootPath + "/")) {
      crumbs.add(storageRoot);
      labels.add(getString(R.string.storage_root_label));
      if (curPath.length() > rootPath.length()) {
        String rel = curPath.substring(rootPath.length() + 1);
        String[] parts = rel.split("/");
        File acc = storageRoot;
        for (String part : parts) {
          if (part.isEmpty()) continue;
          acc = new File(acc, part);
          crumbs.add(acc);
          labels.add(part);
        }
      }
    } else {
      File f = currentDir;
      List<File> rev = new ArrayList<>();
      while (f != null) {
        rev.add(0, f);
        f = f.getParentFile();
      }
      for (File node : rev) {
        crumbs.add(node);
        labels.add(node.getName().isEmpty() ? "/" : node.getName());
      }
    }

    int primaryColor = ContextCompat.getColor(ctx, R.color.colorPrimary);
    int secondaryColor = ContextCompat.getColor(ctx, R.color.textSecondary);

    for (int i = 0; i < crumbs.size(); i++) {
      final File target = crumbs.get(i);
      boolean isLast = (i == crumbs.size() - 1);

      TextView tv = new TextView(ctx);
      tv.setText(labels.get(i));
      tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
      tv.setTextColor(isLast ? primaryColor : secondaryColor);
      tv.setTypeface(null, isLast ? Typeface.BOLD : Typeface.NORMAL);
      tv.setPadding(dp(6), dp(4), dp(6), dp(4));
      tv.setClickable(true);
      tv.setOnClickListener(v -> navigateTo(target));
      breadcrumbContainer.addView(tv);

      if (!isLast) {
        ImageView sep = new ImageView(ctx);
        sep.setImageResource(R.drawable.ic_chevron_right);
        sep.setImageTintList(ColorStateList.valueOf(secondaryColor));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(16), dp(16));
        sep.setLayoutParams(lp);
        breadcrumbContainer.addView(sep);
      }
    }

    breadcrumbScroll.post(() -> breadcrumbScroll.fullScroll(View.FOCUS_RIGHT));
  }

  private void loadSubfolders() {
    items.clear();

    File parent = currentDir.getParentFile();
    if (parent != null
        && parent.canRead()
        && !currentDir.getAbsolutePath().equals(storageRoot.getAbsolutePath())) {
      items.add(new FolderItem(parent, "..", getString(R.string.parent_directory), true));
    }

    File[] children = currentDir.listFiles();
    List<File> dirs = new ArrayList<>();
    if (children != null) {
      for (File f : children) {
        if (f.isDirectory() && !f.getName().startsWith(".")) {
          dirs.add(f);
        }
      }
    }

    File[] sorted = dirs.toArray(new File[0]);
    Arrays.sort(
        sorted,
        new Comparator<File>() {
          @Override
          public int compare(File a, File b) {
            return a.getName().compareToIgnoreCase(b.getName());
          }
        });

    for (File d : sorted) {
      String[] subNames = d.list();
      int count = subNames != null ? subNames.length : 0;
      String meta = count == 0 ? "Empty" : (count == 1 ? "1 item" : count + " items");
      items.add(new FolderItem(d, d.getName(), meta, false));
    }

    adapter.notifyDataSetChanged();

    boolean hasSubfolders = !dirs.isEmpty();
    boolean hasParentRow = !items.isEmpty() && items.get(0).isParent;
    if (!hasSubfolders && !hasParentRow) {
      emptyFolderView.setVisibility(View.VISIBLE);
      recyclerView.setVisibility(View.GONE);
    } else {
      emptyFolderView.setVisibility(hasSubfolders ? View.GONE : View.VISIBLE);
      recyclerView.setVisibility(View.VISIBLE);
    }
  }

  private void showCreateFolderDialog() {
    Context ctx = requireContext();
    FrameLayout container = new FrameLayout(ctx);
    int pad = dp(20);
    container.setPadding(pad, dp(8), pad, 0);

    TextInputLayout inputLayout =
        new TextInputLayout(
            ctx, null, com.google.android.material.R.attr.textInputOutlinedStyle);
    inputLayout.setHint(getString(R.string.folder_name_hint));
    inputLayout.setBoxCornerRadii(dp(12), dp(12), dp(12), dp(12));

    TextInputEditText editText = new TextInputEditText(inputLayout.getContext());
    editText.setSingleLine(true);
    inputLayout.addView(editText);
    container.addView(inputLayout);

    new MaterialAlertDialogBuilder(ctx)
        .setTitle(R.string.new_folder)
        .setView(container)
        .setPositiveButton(
            R.string.create,
            (dialog, which) -> {
              String name =
                  editText.getText() != null ? editText.getText().toString().trim() : "";
              if (name.isEmpty() || name.contains("/") || "..".equals(name)) {
                Toast.makeText(ctx, R.string.folder_create_failed, Toast.LENGTH_SHORT).show();
                return;
              }
              File newDir = new File(currentDir, name);
              if (newDir.exists() || newDir.mkdirs()) {
                Toast.makeText(ctx, R.string.folder_created, Toast.LENGTH_SHORT).show();
                navigateTo(newDir);
              } else {
                Toast.makeText(ctx, R.string.folder_create_failed, Toast.LENGTH_SHORT).show();
              }
            })
        .setNegativeButton(android.R.string.cancel, null)
        .show();
  }

  private int dp(int value) {
    return Math.round(
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
  }

  private static final class FolderItem {
    final File file;
    final String name;
    final String meta;
    final boolean isParent;

    FolderItem(File file, String name, String meta, boolean isParent) {
      this.file = file;
      this.name = name;
      this.meta = meta;
      this.isParent = isParent;
    }
  }

  private static final class FolderAdapter extends RecyclerView.Adapter<FolderAdapter.Holder> {
    interface OnItemClick {
      void onClick(FolderItem item);
    }

    private final List<FolderItem> data;
    private final OnItemClick listener;

    FolderAdapter(List<FolderItem> data, OnItemClick listener) {
      this.data = data;
      this.listener = listener;
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
      View v =
          LayoutInflater.from(parent.getContext()).inflate(R.layout.item_folder, parent, false);
      return new Holder(v);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
      FolderItem item = data.get(position);
      Context ctx = holder.itemView.getContext();
      holder.name.setText(item.name);
      holder.meta.setText(item.meta);

      if (item.isParent) {
        holder.iconBg.setBackgroundTintList(
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.primaryContainer)));
        holder.icon.setImageResource(R.drawable.ic_arrow_up);
        holder.icon.setImageTintList(
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.onPrimaryContainer)));
        holder.chevron.setVisibility(View.GONE);
      } else {
        holder.iconBg.setBackgroundTintList(
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.folderIconBg)));
        holder.icon.setImageResource(R.drawable.ic_folder);
        holder.icon.setImageTintList(
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.folderIconTint)));
        holder.chevron.setVisibility(View.VISIBLE);
      }

      holder.itemView.setOnClickListener(v -> listener.onClick(item));
    }

    @Override
    public int getItemCount() {
      return data.size();
    }

    static final class Holder extends RecyclerView.ViewHolder {
      final View iconBg;
      final ImageView icon;
      final TextView name;
      final TextView meta;
      final ImageView chevron;

      Holder(@NonNull View itemView) {
        super(itemView);
        iconBg = itemView.findViewById(R.id.item_icon_bg);
        icon = itemView.findViewById(R.id.item_icon);
        name = itemView.findViewById(R.id.item_name);
        meta = itemView.findViewById(R.id.item_meta);
        chevron = itemView.findViewById(R.id.item_chevron);
      }
    }
  }
}
