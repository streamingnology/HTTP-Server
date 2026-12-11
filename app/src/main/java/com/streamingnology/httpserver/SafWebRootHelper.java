package com.streamingnology.httpserver;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.webkit.MimeTypeMap;

import androidx.documentfile.provider.DocumentFile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves HTTP GET requests against an Android Storage Access Framework (SAF)
 * document tree URI granted via Intent.ACTION_OPEN_DOCUMENT_TREE.
 */
public final class SafWebRootHelper {

  private static final Map<String, String> EXTENSION_MIME_MAP = new HashMap<>();

  static {
    EXTENSION_MIME_MAP.put("txt", "text/plain; charset=utf-8");
    EXTENSION_MIME_MAP.put("html", "text/html; charset=utf-8");
    EXTENSION_MIME_MAP.put("htm", "text/html; charset=utf-8");
    EXTENSION_MIME_MAP.put("css", "text/css; charset=utf-8");
    EXTENSION_MIME_MAP.put("js", "application/javascript; charset=utf-8");
    EXTENSION_MIME_MAP.put("json", "application/json; charset=utf-8");
    EXTENSION_MIME_MAP.put("xml", "application/xml; charset=utf-8");
    EXTENSION_MIME_MAP.put("gif", "image/gif");
    EXTENSION_MIME_MAP.put("jpg", "image/jpeg");
    EXTENSION_MIME_MAP.put("jpeg", "image/jpeg");
    EXTENSION_MIME_MAP.put("png", "image/png");
    EXTENSION_MIME_MAP.put("webp", "image/webp");
    EXTENSION_MIME_MAP.put("svg", "image/svg+xml");
    EXTENSION_MIME_MAP.put("ico", "image/x-icon");
    EXTENSION_MIME_MAP.put("m3u8", "application/vnd.apple.mpegurl");
    EXTENSION_MIME_MAP.put("ts", "video/MP2T");
    EXTENSION_MIME_MAP.put("mp4", "video/mp4");
    EXTENSION_MIME_MAP.put("webm", "video/webm");
    EXTENSION_MIME_MAP.put("mkv", "video/x-matroska");
    EXTENSION_MIME_MAP.put("mp3", "audio/mpeg");
    EXTENSION_MIME_MAP.put("wav", "audio/wav");
    EXTENSION_MIME_MAP.put("pdf", "application/pdf");
    EXTENSION_MIME_MAP.put("zip", "application/zip");
  }

  private SafWebRootHelper() {}

  public static final class SafHttpResult {
    public final int statusCode;
    public final boolean isDirectory;
    public final int fd;
    public final String mimeType;
    public final String htmlBody;

    private SafHttpResult(
        int statusCode, boolean isDirectory, int fd, String mimeType, String htmlBody) {
      this.statusCode = statusCode;
      this.isDirectory = isDirectory;
      this.fd = fd;
      this.mimeType = mimeType != null ? mimeType : "application/octet-stream";
      this.htmlBody = htmlBody != null ? htmlBody : "";
    }

    public static SafHttpResult forDirectory(String htmlBody) {
      return new SafHttpResult(200, true, -1, "text/html; charset=utf-8", htmlBody);
    }

    public static SafHttpResult forFile(int detachedFd, String mimeType) {
      return new SafHttpResult(200, false, detachedFd, mimeType, "");
    }

    public static SafHttpResult forError(int statusCode) {
      return new SafHttpResult(statusCode, false, -1, "text/plain; charset=utf-8", "");
    }
  }

  private static final class ChildEntry {
    final String documentId;
    final String displayName;
    final String mimeType;
    final boolean isDirectory;

    ChildEntry(String documentId, String displayName, String mimeType) {
      this.documentId = documentId;
      this.displayName = displayName;
      this.mimeType = mimeType;
      this.isDirectory = DocumentsContract.Document.MIME_TYPE_DIR.equals(mimeType);
    }
  }

  public static boolean isSafUri(String rootSetting) {
    return rootSetting != null && rootSetting.startsWith("content://");
  }

  public static boolean hasValidWebRoot(Context context, String rootSetting) {
    if (rootSetting == null || rootSetting.isEmpty()) {
      return false;
    }
    if (isSafUri(rootSetting)) {
      try {
        Uri treeUri = Uri.parse(rootSetting);
        DocumentFile doc = DocumentFile.fromTreeUri(context, treeUri);
        return doc != null && doc.canRead();
      } catch (Exception e) {
        return false;
      }
    }
    // Legacy "/storage/emulated/0" path is inaccessible under Scoped Storage without permission
    if (rootSetting.startsWith("/storage/emulated/0")
        && !rootSetting.contains(context.getPackageName())) {
      return false;
    }
    java.io.File dir = new java.io.File(rootSetting);
    return dir.exists() && dir.isDirectory() && dir.canRead();
  }

  public static String getDisplayName(Context context, String rootSetting) {
    if (!hasValidWebRoot(context, rootSetting)) {
      return "/storage/emulated/0";
    }
    if (isSafUri(rootSetting)) {
      try {
        Uri treeUri = Uri.parse(rootSetting);
        String docId = DocumentsContract.getTreeDocumentId(treeUri);
        if (docId != null && docId.startsWith("primary:")) {
          String sub = docId.substring("primary:".length());
          return sub.isEmpty() ? "Internal Storage /" : "Internal Storage / " + sub;
        }
        if (docId != null && !docId.isEmpty()) {
          return docId;
        }
        DocumentFile doc = DocumentFile.fromTreeUri(context, treeUri);
        if (doc != null && doc.getName() != null) {
          return doc.getName();
        }
      } catch (Exception ignored) {
      }
      return Uri.decode(rootSetting);
    }
    return rootSetting;
  }

  public static SafHttpResult resolve(
      Context context, String treeUriString, String rawUriPath, String decodedPath) {
    if (context == null || !isSafUri(treeUriString)) {
      return SafHttpResult.forError(404);
    }
    if (decodedPath == null) {
      decodedPath = "/";
    }
    if (decodedPath.contains("..")) {
      return SafHttpResult.forError(403);
    }

    try {
      Uri treeUri = Uri.parse(treeUriString);
      ContentResolver resolver = context.getContentResolver();
      String currentDocId = DocumentsContract.getTreeDocumentId(treeUri);
      String currentMime = DocumentsContract.Document.MIME_TYPE_DIR;
      String currentName = "";

      String[] rawSegments = decodedPath.split("/");
      for (String seg : rawSegments) {
        if (seg == null || seg.isEmpty() || ".".equals(seg)) {
          continue;
        }
        if ("..".equals(seg)) {
          return SafHttpResult.forError(403);
        }
        if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(currentMime)) {
          return SafHttpResult.forError(404);
        }

        ChildEntry match = findChildByName(resolver, treeUri, currentDocId, seg);
        if (match == null) {
          return SafHttpResult.forError(404);
        }
        currentDocId = match.documentId;
        currentMime = match.mimeType;
        currentName = match.displayName;
      }

      if (DocumentsContract.Document.MIME_TYPE_DIR.equals(currentMime)) {
        List<ChildEntry> children = listChildren(resolver, treeUri, currentDocId);
        String html = buildDirectoryListingHtml(rawUriPath, decodedPath, children);
        return SafHttpResult.forDirectory(html);
      } else {
        Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentDocId);
        ParcelFileDescriptor pfd = resolver.openFileDescriptor(fileUri, "r");
        if (pfd == null) {
          return SafHttpResult.forError(404);
        }
        String mimeType = resolveMimeType(currentName, currentMime);
        int fd = pfd.detachFd();
        return SafHttpResult.forFile(fd, mimeType);
      }
    } catch (SecurityException se) {
      return SafHttpResult.forError(403);
    } catch (Exception e) {
      return SafHttpResult.forError(404);
    }
  }

  private static ChildEntry findChildByName(
      ContentResolver resolver, Uri treeUri, String parentDocId, String targetName) {
    Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
    String[] projection = new String[] {
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    };
    try (Cursor cursor = resolver.query(childrenUri, projection, null, null, null)) {
      if (cursor == null) {
        return null;
      }
      while (cursor.moveToNext()) {
        String name = cursor.getString(1);
        if (targetName.equals(name)) {
          String docId = cursor.getString(0);
          String mime = cursor.getString(2);
          return new ChildEntry(docId, name, mime);
        }
      }
    }
    return null;
  }

  private static List<ChildEntry> listChildren(
      ContentResolver resolver, Uri treeUri, String parentDocId) {
    List<ChildEntry> list = new ArrayList<>();
    Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
    String[] projection = new String[] {
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    };
    try (Cursor cursor = resolver.query(childrenUri, projection, null, null, null)) {
      if (cursor != null) {
        while (cursor.moveToNext()) {
          String docId = cursor.getString(0);
          String name = cursor.getString(1);
          String mime = cursor.getString(2);
          if (docId != null && name != null) {
            list.add(new ChildEntry(docId, name, mime));
          }
        }
      }
    }
    Collections.sort(
        list,
        new Comparator<ChildEntry>() {
          @Override
          public int compare(ChildEntry a, ChildEntry b) {
            if (a.isDirectory != b.isDirectory) {
              return a.isDirectory ? -1 : 1;
            }
            return a.displayName.compareToIgnoreCase(b.displayName);
          }
        });
    return list;
  }

  private static String buildDirectoryListingHtml(
      String rawUriPath, String decodedPath, List<ChildEntry> children) {
    String safePath = (rawUriPath == null || rawUriPath.isEmpty()) ? "/" : rawUriPath;
    String trailingSlash = safePath.endsWith("/") ? "" : "/";
    String title = escapeHtml((decodedPath == null || decodedPath.isEmpty()) ? "/" : decodedPath);

    StringBuilder sb = new StringBuilder(1024);
    sb.append("<!DOCTYPE html>\n<html>\n<head>\n")
        .append("  <meta charset=\"utf-8\">\n")
        .append("  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        .append("  <title>").append(title).append("</title>\n")
        .append("  <base href=\"").append(escapeHtml(safePath)).append(trailingSlash).append("\">\n")
        .append("</head>\n<body>\n")
        .append("  <h1>").append(title).append("</h1>\n")
        .append("  <ul>\n");

    if (!"/".equals(decodedPath) && !decodedPath.isEmpty()) {
      sb.append("    <li><a href=\"../\">../</a></li>\n");
    }

    for (ChildEntry entry : children) {
      String encodedHref = Uri.encode(entry.displayName) + (entry.isDirectory ? "/" : "");
      String label = escapeHtml(entry.displayName) + (entry.isDirectory ? "/" : "");
      sb.append("    <li><a href=\"")
          .append(escapeHtml(encodedHref))
          .append("\">")
          .append(label)
          .append("</a></li>\n");
    }

    sb.append("  </ul>\n</body>\n</html>\n");
    return sb.toString();
  }

  private static String resolveMimeType(String fileName, String providerMime) {
    if (fileName != null) {
      int dot = fileName.lastIndexOf('.');
      if (dot >= 0 && dot + 1 < fileName.length()) {
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.US);
        String mapped = EXTENSION_MIME_MAP.get(ext);
        if (mapped != null) {
          return mapped;
        }
        String systemMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (systemMime != null && !systemMime.isEmpty()) {
          return systemMime;
        }
      }
    }
    if (providerMime != null
        && !providerMime.isEmpty()
        && !"application/octet-stream".equalsIgnoreCase(providerMime)) {
      return providerMime;
    }
    return "application/octet-stream";
  }

  private static String escapeHtml(String input) {
    if (input == null) {
      return "";
    }
    StringBuilder out = new StringBuilder(input.length() + 16);
    for (int i = 0; i < input.length(); i++) {
      char c = input.charAt(i);
      switch (c) {
        case '&':
          out.append("&amp;");
          break;
        case '<':
          out.append("&lt;");
          break;
        case '>':
          out.append("&gt;");
          break;
        case '"':
          out.append("&quot;");
          break;
        case '\'':
          out.append("&#39;");
          break;
        default:
          out.append(c);
          break;
      }
    }
    return out.toString();
  }
}
