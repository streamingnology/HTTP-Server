/******************************************************************************
 |
 | Copyright (c) 2018 streamingnology Inc (https://github.com/streamingnology)
 |
 | This file is part of HTTP Server
 |
 | Permission is hereby granted, free of charge, to any person obtaining a copy
 | of this software and associated documentation files (the "Software"), to deal
 | in the Software without restriction, including without limitation the rights
 | to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 | copies of the Software, and to permit persons to whom the Software is
 | furnished to do so, subject to the following conditions:
 |
 | The above copyright notice and this permission notice shall be included in all
 | opies or substantial portions of the Software.
 |
 | THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 | MPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 | FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 | AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 | LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 | OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 | OFTWARE.
 ******************************************************************************/

package com.streamingnology.httpserver;

import static android.content.Context.MODE_PRIVATE;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

public class PlaceholderFragment extends Fragment {
  private static final String ARG_SECTION_NUMBER = "section_number";
  private static final String PREFS_NAME = "UserSettings";
  private static final String PREFS_ROOT = "webroot";
  private static final String PREFS_PORT = "listenport";
  private static final String PREFS_ALLOW_UPLOAD = "allow_upload";

  private static final int PENDING_NONE = 0;
  private static final int PENDING_START_SERVER = 1;
  private static final int PENDING_PICK_FOLDER = 2;

  private String serverroot = defaultStorageRoot();
  private int serverport = 8080;
  private boolean allowUpload = false;
  private static HTTPServer httpServer = null;

  // MainPage views
  private View statusIconBg;
  private ImageView statusIcon;
  private TextView textViewStatusContent;
  private TextView textViewStatusSubtitle;
  private MaterialButton buttonToggleServer;
  private TextView textViewTestUri;
  private TextView textViewMainWebRoot;

  // Settings views
  private TextView textViewWebRoot;
  private EditText editTextListenport;
  private MaterialSwitch switchAllowUpload;
  private boolean updatingUploadSwitch = false;
  private View permIconBg;
  private ImageView permIcon;
  private TextView tvPermissionStatus;

  // About views
  private View cardPrivacy;

  private int pendingPermissionAction = PENDING_NONE;
  private ActivityResultLauncher<Intent> allFilesAccessLauncher;
  private ActivityResultLauncher<String> legacyReadStorageLauncher;

  public PlaceholderFragment() {}

  private static String defaultStorageRoot() {
    return Environment.getExternalStorageDirectory().getAbsolutePath();
  }

  public static PlaceholderFragment newInstance(int sectionNumber) {
    PlaceholderFragment fragment = new PlaceholderFragment();
    Bundle args = new Bundle();
    args.putInt(ARG_SECTION_NUMBER, sectionNumber);
    fragment.setArguments(args);
    return fragment;
  }

  @Override
  public void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);

    allFilesAccessLauncher =
        registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> handlePermissionResult());

    legacyReadStorageLauncher =
        registerForActivityResult(
            new ActivityResultContracts.RequestPermission(),
            isGranted -> handlePermissionResult());

    getParentFragmentManager()
        .setFragmentResultListener(
            FolderPickerBottomSheet.REQUEST_KEY,
            this,
            (requestKey, bundle) -> {
              String selectedPath = bundle.getString(FolderPickerBottomSheet.RESULT_PATH);
              Context ctx = getContext();
              if (ctx != null && selectedPath != null && !selectedPath.isEmpty()) {
                serverroot = selectedPath;
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                prefs.edit().putString(PREFS_ROOT, serverroot).apply();
                if (httpServer != null) {
                  stopHttpServer();
                  startHttpServer();
                }
                notifyAllTabs();
              }
            });
  }

  private void handlePermissionResult() {
    int action = pendingPermissionAction;
    pendingPermissionAction = PENDING_NONE;
    notifyAllTabs();

    Context ctx = getContext();
    if (ctx == null || !hasStorageAccess(ctx)) {
      return;
    }
    if (action == PENDING_START_SERVER) {
      startHttpServer();
    } else if (action == PENDING_PICK_FOLDER) {
      openFolderPickerSheet();
    }
  }

  private boolean hasStorageAccess(Context context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      return Environment.isExternalStorageManager();
    }
    return ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        == PackageManager.PERMISSION_GRANTED;
  }

  private void requestStorageAccessWithDisclosure(int pendingAction) {
    Context ctx = getContext();
    if (ctx == null) {
      return;
    }
    pendingPermissionAction = pendingAction;

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      new MaterialAlertDialogBuilder(ctx)
          .setTitle(R.string.all_files_permission_title)
          .setMessage(R.string.all_files_permission_message)
          .setPositiveButton(
              R.string.grant_permission,
              (dialog, which) -> launchAllFilesPermissionSettings(ctx))
          .setNegativeButton(
              android.R.string.cancel, (dialog, which) -> pendingPermissionAction = PENDING_NONE)
          .show();
    } else {
      legacyReadStorageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
    }
  }

  private void launchAllFilesPermissionSettings(Context ctx) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      try {
        Intent intent =
            new Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + ctx.getPackageName()));
        allFilesAccessLauncher.launch(intent);
      } catch (Exception e) {
        Intent fallback = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
        allFilesAccessLauncher.launch(fallback);
      }
    } else {
      legacyReadStorageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
    }
  }

  @Override
  public View onCreateView(
      @NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
    int section = getArguments() != null ? getArguments().getInt(ARG_SECTION_NUMBER, 1) : 1;
    View rootView;

    if (section == 1) {
      rootView = inflater.inflate(R.layout.fragment_mainpage, container, false);
      statusIconBg = rootView.findViewById(R.id.status_icon_bg);
      statusIcon = rootView.findViewById(R.id.status_icon);
      textViewStatusContent = rootView.findViewById(R.id.statuscontent);
      textViewStatusSubtitle = rootView.findViewById(R.id.status_subtitle);
      buttonToggleServer = rootView.findViewById(R.id.btn_toggle_server);
      textViewTestUri = rootView.findViewById(R.id.testuri);
      textViewMainWebRoot = rootView.findViewById(R.id.main_webroot_summary);

      buttonToggleServer.setOnClickListener(
          v -> {
            if (httpServer == null) {
              Context ctx = getContext();
              if (ctx != null && !hasStorageAccess(ctx)) {
                requestStorageAccessWithDisclosure(PENDING_START_SERVER);
                return;
              }
              startHttpServer();
            } else {
              stopHttpServer();
            }
          });

      rootView.findViewById(R.id.btn_copy_url).setOnClickListener(v -> copyServerUrl());
      rootView.findViewById(R.id.btn_open_url).setOnClickListener(v -> openServerUrlInBrowser());
      rootView.findViewById(R.id.btn_main_change_folder).setOnClickListener(v -> onPickFolderClicked());
      rootView.findViewById(R.id.row_quick_folder).setOnClickListener(v -> onPickFolderClicked());
    } else if (section == 2) {
      rootView = inflater.inflate(R.layout.fragment_settings, container, false);
      textViewWebRoot = rootView.findViewById(R.id.webroot2);
      editTextListenport = rootView.findViewById(R.id.listenport);
      switchAllowUpload = rootView.findViewById(R.id.switch_allow_upload);
      permIconBg = rootView.findViewById(R.id.perm_icon_bg);
      permIcon = rootView.findViewById(R.id.perm_icon);
      tvPermissionStatus = rootView.findViewById(R.id.tv_permission_status);

      textViewWebRoot.setOnClickListener(v -> onPickFolderClicked());
      rootView.findViewById(R.id.btn_pick_folder).setOnClickListener(v -> onPickFolderClicked());

      rootView.findViewById(R.id.btn_save_port).setOnClickListener(v -> savePortSetting(true));
      editTextListenport.setOnEditorActionListener(
          (v, actionId, event) -> {
            savePortSetting(true);
            return false;
          });

      if (switchAllowUpload != null) {
        switchAllowUpload.setOnCheckedChangeListener(
            (buttonView, isChecked) -> {
              if (updatingUploadSwitch) {
                return;
              }
              Context ctx = getContext();
              allowUpload = isChecked;
              if (ctx != null) {
                ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREFS_ALLOW_UPLOAD, allowUpload)
                    .apply();
                Toast.makeText(
                        ctx,
                        allowUpload
                            ? R.string.web_upload_enabled_toast
                            : R.string.web_upload_disabled_toast,
                        Toast.LENGTH_SHORT)
                    .show();
              }
              if (httpServer != null) {
                httpServer.setUploadEnabled(allowUpload);
              }
              notifyAllTabs();
            });
      }

      rootView
          .findViewById(R.id.btn_manage_permission)
          .setOnClickListener(
              v -> {
                Context ctx = getContext();
                if (ctx != null) {
                  launchAllFilesPermissionSettings(ctx);
                }
              });
    } else {
      rootView = inflater.inflate(R.layout.fragment_about, container, false);
      cardPrivacy = rootView.findViewById(R.id.card_privacy);

      rootView
          .findViewById(R.id.row_libevent)
          .setOnClickListener(v -> openExternalUrl("https://libevent.org"));
      rootView
          .findViewById(R.id.row_rapidjson)
          .setOnClickListener(v -> openExternalUrl("https://github.com/Tencent/rapidjson"));
      rootView
          .findViewById(R.id.row_github)
          .setOnClickListener(v -> openExternalUrl("https://github.com/streamingnology/HTTP-Server"));

      View btnPrivacy = rootView.findViewById(R.id.btn_privacy_settings);
      if (btnPrivacy != null) {
        btnPrivacy.setOnClickListener(
            v -> {
              Activity activity = getActivity();
              if (activity != null) {
                GoogleMobileAdsConsentManager.getInstance(activity)
                    .showPrivacyOptionsForm(activity, formError -> updatePrivacyVisibility());
              }
            });
      }
    }

    refreshUiState();
    return rootView;
  }

  public void refreshUiState() {
    showUserSettings();
    showTestUri();
    updateStatus();
    updatePermissionCard();
    updatePrivacyVisibility();
  }

  private void notifyAllTabs() {
    Activity activity = getActivity();
    if (activity instanceof MainActivity) {
      ((MainActivity) activity).notifyFragmentsUpdated();
    } else {
      refreshUiState();
    }
  }

  private void onPickFolderClicked() {
    Context ctx = getContext();
    if (ctx == null) {
      return;
    }
    if (!hasStorageAccess(ctx)) {
      requestStorageAccessWithDisclosure(PENDING_PICK_FOLDER);
      return;
    }
    openFolderPickerSheet();
  }

  private void openFolderPickerSheet() {
    showUserSettings();
    FolderPickerBottomSheet sheet = FolderPickerBottomSheet.newInstance(serverroot);
    sheet.show(getParentFragmentManager(), "FolderPickerBottomSheet");
  }

  private void copyServerUrl() {
    Context ctx = getContext();
    if (ctx == null || textViewTestUri == null) {
      return;
    }
    String url = textViewTestUri.getText().toString();
    ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
    if (cm != null) {
      cm.setPrimaryClip(ClipData.newPlainText("HTTP Server URL", url));
      Toast.makeText(ctx, R.string.url_copied, Toast.LENGTH_SHORT).show();
    }
  }

  private void openServerUrlInBrowser() {
    if (textViewTestUri == null) {
      return;
    }
    openExternalUrl(textViewTestUri.getText().toString());
  }

  private void openExternalUrl(String url) {
    Context ctx = getContext();
    if (ctx == null || url == null || url.isEmpty()) {
      return;
    }
    try {
      startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
    } catch (Exception ignored) {
    }
  }

  private void updatePrivacyVisibility() {
    if (cardPrivacy == null) {
      return;
    }
    Context ctx = getContext();
    if (ctx != null && GoogleMobileAdsConsentManager.getInstance(ctx).isPrivacyOptionsRequired()) {
      cardPrivacy.setVisibility(View.VISIBLE);
    } else {
      cardPrivacy.setVisibility(View.GONE);
    }
  }

  private void updatePermissionCard() {
    Context ctx = getContext();
    if (ctx == null || tvPermissionStatus == null || permIconBg == null || permIcon == null) {
      return;
    }
    if (hasStorageAccess(ctx)) {
      tvPermissionStatus.setText(R.string.permission_granted);
      permIconBg.setBackgroundTintList(
          ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.statusRunningBg)));
      permIcon.setImageTintList(
          ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.statusRunningText)));
    } else {
      tvPermissionStatus.setText(R.string.permission_not_granted);
      permIconBg.setBackgroundTintList(
          ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.warningBg)));
      permIcon.setImageTintList(
          ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.warningText)));
    }
  }

  @Override
  public void onResume() {
    super.onResume();
    refreshUiState();
  }

  private void startHttpServer() {
    Context ctx = getContext();
    if (ctx == null || httpServer != null) {
      return;
    }
    showUserSettings();
    httpServer = new HTTPServer(ctx);
    httpServer.setParameter(serverroot, serverport, allowUpload);
    httpServer.open();
    int result = httpServer.start();
    if (result != 0) {
      String err = httpServer.getErrorMessage();
      new MaterialAlertDialogBuilder(ctx)
          .setMessage(err)
          .setPositiveButton(android.R.string.ok, null)
          .show();
      httpServer.stop();
      httpServer = null;
    }
    notifyAllTabs();
  }

  private void stopHttpServer() {
    if (httpServer != null) {
      httpServer.stop();
      httpServer = null;
    }
    notifyAllTabs();
  }

  private void savePortSetting(boolean showFeedback) {
    Context ctx = getContext();
    if (ctx == null || editTextListenport == null) {
      return;
    }
    SharedPreferences userSettings = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
    try {
      int port = Integer.parseInt(editTextListenport.getText().toString().trim());
      if (port <= 0 || port >= 65535) {
        port = 8080;
        editTextListenport.setText(String.valueOf(port));
        new MaterialAlertDialogBuilder(ctx)
            .setMessage("Invalid Port, please input number between 1 and 65534")
            .setPositiveButton(android.R.string.ok, null)
            .show();
      }
      boolean changed = (port != serverport);
      serverport = port;
      userSettings.edit().putInt(PREFS_PORT, port).apply();
      if (changed && httpServer != null) {
        stopHttpServer();
        startHttpServer();
      } else {
        notifyAllTabs();
      }
      if (showFeedback) {
        Toast.makeText(ctx, R.string.port_saved, Toast.LENGTH_SHORT).show();
      }
    } catch (Exception ignored) {
    }
  }

  private void showUserSettings() {
    Context ctx = getContext();
    if (ctx == null) {
      return;
    }
    SharedPreferences userSettings = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
    String savedRoot = userSettings.getString(PREFS_ROOT, defaultStorageRoot());
    if (savedRoot == null || savedRoot.isEmpty() || savedRoot.startsWith("content://")) {
      savedRoot = defaultStorageRoot();
      userSettings.edit().putString(PREFS_ROOT, savedRoot).apply();
    }
    serverroot = savedRoot;
    serverport = userSettings.getInt(PREFS_PORT, 8080);
    allowUpload = userSettings.getBoolean(PREFS_ALLOW_UPLOAD, false);

    if (textViewWebRoot != null) {
      textViewWebRoot.setText(serverroot);
    }
    if (textViewMainWebRoot != null) {
      textViewMainWebRoot.setText(serverroot);
    }
    if (editTextListenport != null && !editTextListenport.hasFocus()) {
      editTextListenport.setText(String.valueOf(serverport));
    }
    if (switchAllowUpload != null && switchAllowUpload.isChecked() != allowUpload) {
      updatingUploadSwitch = true;
      switchAllowUpload.setChecked(allowUpload);
      updatingUploadSwitch = false;
    }
  }

  private void showTestUri() {
    Context ctx = getContext();
    if (textViewTestUri != null && ctx != null) {
      String ip = GetIPAddressUtil.getWifiIP(ctx);
      if (ip == null) {
        ip = "127.0.0.1";
      }
      String testuri = "http://" + ip + ":" + serverport;
      textViewTestUri.setText(testuri);
    }
  }

  private void updateStatus() {
    Context ctx = getContext();
    if (ctx == null || buttonToggleServer == null || textViewStatusContent == null) {
      return;
    }
    if (httpServer == null) {
      textViewStatusContent.setText(R.string.stopped);
      textViewStatusContent.setTextColor(ContextCompat.getColor(ctx, R.color.statusStoppedText));
      textViewStatusContent.setBackgroundTintList(
          ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.statusStoppedBg)));
      if (textViewStatusSubtitle != null) {
        textViewStatusSubtitle.setText(R.string.server_stopped_hint);
      }
      if (statusIconBg != null && statusIcon != null) {
        statusIconBg.setBackgroundTintList(
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.statusStoppedIconBg)));
        statusIcon.setImageTintList(
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.statusStoppedIconTint)));
      }
      buttonToggleServer.setText(R.string.start_server);
      buttonToggleServer.setIconResource(R.drawable.ic_play);
      buttonToggleServer.setBackgroundTintList(
          ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.colorPrimary)));
    } else {
      textViewStatusContent.setText(R.string.running);
      textViewStatusContent.setTextColor(ContextCompat.getColor(ctx, R.color.statusRunningText));
      textViewStatusContent.setBackgroundTintList(
          ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.statusRunningBg)));
      if (textViewStatusSubtitle != null) {
        textViewStatusSubtitle.setText(R.string.server_running_hint);
      }
      if (statusIconBg != null && statusIcon != null) {
        statusIconBg.setBackgroundTintList(
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.statusRunningIconBg)));
        statusIcon.setImageTintList(
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.statusRunningText)));
      }
      buttonToggleServer.setText(R.string.stop_server);
      buttonToggleServer.setIconResource(R.drawable.ic_stop);
      buttonToggleServer.setBackgroundTintList(
          ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.dangerColor)));
    }
  }
}
