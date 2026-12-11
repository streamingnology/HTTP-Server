package com.streamingnology.httpserver;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.webkit.MimeTypeMap;

import androidx.documentfile.provider.DocumentFile;

import org.json.JSONObject;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves HTTP GET and chunked upload POST requests against an Android Storage Access Framework
 * (SAF) document tree URI granted via Intent.ACTION_OPEN_DOCUMENT_TREE.
 */
public final class SafWebRootHelper {

  private static final Map<String, String> EXTENSION_MIME_MAP = new HashMap<>();
  private static final ConcurrentHashMap<String, SafUploadSession> ACTIVE_UPLOADS =
      new ConcurrentHashMap<>();

  private static final class SafUploadSession {
    final Uri documentUri;
    final String savedName;
    long bytesWritten;

    SafUploadSession(Uri documentUri, String savedName) {
      this.documentUri = documentUri;
      this.savedName = savedName;
      this.bytesWritten = 0;
    }
  }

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

  public static final class SafUploadResult {
    public final int statusCode;
    public final String jsonBody;

    public SafUploadResult(int statusCode, String jsonBody) {
      this.statusCode = statusCode;
      this.jsonBody = jsonBody != null ? jsonBody : "{}";
    }

    public static SafUploadResult error(int statusCode, String message) {
      try {
        JSONObject obj = new JSONObject();
        obj.put("ok", false);
        obj.put("error", message != null ? message : "Upload failed.");
        return new SafUploadResult(statusCode, obj.toString());
      } catch (Exception e) {
        return new SafUploadResult(statusCode, "{\"ok\":false,\"error\":\"Upload failed.\"}");
      }
    }
  }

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
    return resolve(context, treeUriString, rawUriPath, decodedPath, false);
  }

  public static SafHttpResult resolve(
      Context context,
      String treeUriString,
      String rawUriPath,
      String decodedPath,
      boolean uploadEnabled) {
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
        String html = buildDirectoryListingHtml(rawUriPath, decodedPath, children, uploadEnabled);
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

  public static SafUploadResult handleUploadChunk(
      Context context,
      String treeUriString,
      String dirPath,
      String fileName,
      String uploadId,
      long offset,
      long totalSize,
      boolean isLast,
      boolean isCancel,
      byte[] data) {
    if (context == null || !isSafUri(treeUriString)) {
      return SafUploadResult.error(404, "SAF web root is not configured.");
    }
    try {
      ContentResolver resolver = context.getContentResolver();
      if (isCancel) {
        SafUploadSession removed = ACTIVE_UPLOADS.remove(uploadId);
        if (removed != null) {
          try {
            DocumentsContract.deleteDocument(resolver, removed.documentUri);
          } catch (Exception ignored) {
          }
        }
        return new SafUploadResult(200, "{\"ok\":true,\"cancelled\":true}");
      }

      SafUploadSession session;
      if (offset == 0) {
        Uri treeUri = Uri.parse(treeUriString);
        String parentDocId = resolveDirectoryDocId(resolver, treeUri, dirPath);
        if (parentDocId == null) {
          return SafUploadResult.error(404, "Target directory does not exist.");
        }
        Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId);
        String mimeType = resolveMimeType(fileName, "application/octet-stream");
        int semi = mimeType.indexOf(';');
        if (semi > 0) {
          mimeType = mimeType.substring(0, semi).trim();
        }
        Uri createdUri = DocumentsContract.createDocument(resolver, parentUri, mimeType, fileName);
        if (createdUri == null) {
          return SafUploadResult.error(500, "Unable to create document in target folder.");
        }
        DocumentFile createdDoc = DocumentFile.fromSingleUri(context, createdUri);
        String savedName =
            (createdDoc != null && createdDoc.getName() != null) ? createdDoc.getName() : fileName;
        session = new SafUploadSession(createdUri, savedName);
        ACTIVE_UPLOADS.put(uploadId, session);
      } else {
        session = ACTIVE_UPLOADS.get(uploadId);
        if (session == null) {
          return SafUploadResult.error(409, "Upload session not found.");
        }
        if (session.bytesWritten != offset) {
          return SafUploadResult.error(409, "Upload offset mismatch.");
        }
      }

      String mode = (offset == 0) ? "wt" : "wa";
      try (OutputStream out = resolver.openOutputStream(session.documentUri, mode)) {
        if (out == null) {
          ACTIVE_UPLOADS.remove(uploadId);
          return SafUploadResult.error(500, "Unable to open output stream for upload.");
        }
        if (data != null && data.length > 0) {
          out.write(data);
          out.flush();
          session.bytesWritten += data.length;
        }
      }

      JSONObject resp = new JSONObject();
      resp.put("ok", true);
      resp.put("done", isLast);
      if (isLast) {
        ACTIVE_UPLOADS.remove(uploadId);
        resp.put("savedName", session.savedName);
        resp.put("bytesWritten", session.bytesWritten);
      } else {
        resp.put("offset", session.bytesWritten);
      }
      return new SafUploadResult(200, resp.toString());
    } catch (SecurityException se) {
      ACTIVE_UPLOADS.remove(uploadId);
      return SafUploadResult.error(403, "Write permission denied for target folder.");
    } catch (Exception e) {
      ACTIVE_UPLOADS.remove(uploadId);
      return SafUploadResult.error(500, "Failed to write uploaded data.");
    }
  }

  private static String resolveDirectoryDocId(
      ContentResolver resolver, Uri treeUri, String dirPath) {
    String currentDocId = DocumentsContract.getTreeDocumentId(treeUri);
    String currentMime = DocumentsContract.Document.MIME_TYPE_DIR;
    if (dirPath == null || dirPath.isEmpty() || "/".equals(dirPath)) {
      return currentDocId;
    }
    String[] segments = dirPath.split("/");
    for (String seg : segments) {
      if (seg == null || seg.isEmpty() || ".".equals(seg)) {
        continue;
      }
      if ("..".equals(seg)) {
        return null;
      }
      if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(currentMime)) {
        return null;
      }
      ChildEntry match = findChildByName(resolver, treeUri, currentDocId, seg);
      if (match == null) {
        return null;
      }
      currentDocId = match.documentId;
      currentMime = match.mimeType;
    }
    return DocumentsContract.Document.MIME_TYPE_DIR.equals(currentMime) ? currentDocId : null;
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
      String rawUriPath, String decodedPath, List<ChildEntry> children, boolean uploadEnabled) {
    String safePath = (rawUriPath == null || rawUriPath.isEmpty()) ? "/" : rawUriPath;
    String trailingSlash = safePath.endsWith("/") ? "" : "/";
    String title = escapeHtml((decodedPath == null || decodedPath.isEmpty()) ? "/" : decodedPath);

    StringBuilder sb = new StringBuilder(2048);
    sb.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n")
        .append("  <meta charset=\"utf-8\">\n")
        .append("  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        .append("  <title>").append(title).append("</title>\n")
        .append("  <base href=\"").append(escapeHtml(safePath)).append(trailingSlash).append("\">\n")
        .append("  <style>\n")
        .append("    :root { color-scheme: light dark; --bg: #f8fafc; --card: #ffffff; --border: #e2e8f0; --text: #0f172a; --muted: #64748b; --accent: #2563eb; --accent-bg: #eff6ff; --danger: #dc2626; --ok: #16a34a; }\n")
        .append("    @media (prefers-color-scheme: dark) { :root { --bg: #0f172a; --card: #1e293b; --border: #334155; --text: #f1f5f9; --muted: #94a3b8; --accent: #60a5fa; --accent-bg: #172554; --danger: #f87171; --ok: #4ade80; } }\n")
        .append("    * { box-sizing: border-box; }\n")
        .append("    body { margin: 0; font-family: system-ui, -apple-system, Segoe UI, Roboto, sans-serif; background: var(--bg); color: var(--text); padding: 20px 16px 40px; }\n")
        .append("    .wrap { max-width: 820px; margin: 0 auto; }\n")
        .append("    h1 { font-size: 1.25rem; margin: 0 0 16px; word-break: break-all; }\n")
        .append("    .card { background: var(--card); border: 1px solid var(--border); border-radius: 14px; overflow: hidden; margin-bottom: 16px; }\n")
        .append("    .upload-box { padding: 18px; }\n")
        .append("    .dropzone { border: 2px dashed var(--border); border-radius: 12px; padding: 22px 16px; text-align: center; transition: border-color .15s, background .15s; cursor: pointer; }\n")
        .append("    .dropzone.dragover { border-color: var(--accent); background: var(--accent-bg); }\n")
        .append("    .dropzone p { margin: 0 0 10px; color: var(--muted); font-size: 0.92rem; }\n")
        .append("    .btn { display: inline-block; background: var(--accent); color: #fff; border: none; border-radius: 8px; padding: 8px 16px; font-size: 0.9rem; font-weight: 600; cursor: pointer; }\n")
        .append("    .btn-sm { background: transparent; color: var(--danger); border: 1px solid var(--border); border-radius: 6px; padding: 3px 9px; font-size: 0.8rem; cursor: pointer; }\n")
        .append("    .queue { margin-top: 12px; display: flex; flex-direction: column; gap: 8px; }\n")
        .append("    .q-item { border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px; font-size: 0.88rem; }\n")
        .append("    .q-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; }\n")
        .append("    .q-name { font-weight: 600; word-break: break-all; }\n")
        .append("    .q-meta { color: var(--muted); font-size: 0.8rem; white-space: nowrap; }\n")
        .append("    progress { width: 100%; height: 8px; accent-color: var(--accent); }\n")
        .append("    .q-status { margin-top: 4px; font-size: 0.8rem; color: var(--muted); }\n")
        .append("    .q-status.ok { color: var(--ok); }\n")
        .append("    .q-status.err { color: var(--danger); }\n")
        .append("    ul.files { list-style: none; margin: 0; padding: 0; }\n")
        .append("    ul.files li { border-bottom: 1px solid var(--border); }\n")
        .append("    ul.files li:last-child { border-bottom: none; }\n")
        .append("    ul.files a { display: block; padding: 12px 16px; color: var(--text); text-decoration: none; word-break: break-all; }\n")
        .append("    ul.files a:hover { background: var(--accent-bg); color: var(--accent); }\n")
        .append("    .empty { padding: 20px 16px; color: var(--muted); text-align: center; font-size: 0.92rem; }\n")
        .append("  </style>\n</head>\n<body>\n<div class=\"wrap\">\n")
        .append("  <h1>").append(title).append("</h1>\n");

    if (uploadEnabled) {
      sb.append("  <div class=\"card upload-box\" id=\"upload-card\" data-dir=\"")
          .append(title)
          .append("\">\n")
          .append("    <div class=\"dropzone\" id=\"dropzone\">\n")
          .append("      <p>Drag &amp; drop files here to upload to this folder</p>\n")
          .append("      <button type=\"button\" class=\"btn\" id=\"pick-btn\">Choose Files</button>\n")
          .append("      <input type=\"file\" id=\"file-input\" multiple hidden>\n")
          .append("    </div>\n")
          .append("    <div class=\"queue\" id=\"upload-queue\"></div>\n")
          .append("  </div>\n");
    }

    sb.append("  <div class=\"card\">\n    <ul class=\"files\">\n");

    if (!"/".equals(decodedPath) && !decodedPath.isEmpty()) {
      sb.append("      <li><a href=\"../\">../</a></li>\n");
    }

    if (children.isEmpty()) {
      sb.append("      <li class=\"empty\">This folder is empty.</li>\n");
    } else {
      for (ChildEntry entry : children) {
        String encodedHref = Uri.encode(entry.displayName) + (entry.isDirectory ? "/" : "");
        String label = escapeHtml(entry.displayName) + (entry.isDirectory ? "/" : "");
        sb.append("      <li><a href=\"")
            .append(escapeHtml(encodedHref))
            .append("\">")
            .append(label)
            .append("</a></li>\n");
      }
    }

    sb.append("    </ul>\n  </div>\n</div>\n");
    if (uploadEnabled) {
      sb.append("<script>\n")
          .append("(function(){const CHUNK=2*1024*1024,card=document.getElementById('upload-card'),dz=document.getElementById('dropzone'),pb=document.getElementById('pick-btn'),fi=document.getElementById('file-input'),q=document.getElementById('upload-queue'),dir=card.dataset.dir||'/';let active=0,okCnt=0;")
          .append("function fmt(b){if(b<1024)return b+' B';if(b<1048576)return(b/1024).toFixed(1)+' KB';if(b<1073741824)return(b/1048576).toFixed(1)+' MB';return(b/1073741824).toFixed(2)+' GB';}")
          .append("async function up(f){const id=Date.now().toString(36)+'_'+Math.random().toString(36).slice(2,10),ac=new AbortController();let can=false;active++;")
          .append("const it=document.createElement('div');it.className='q-item';const top=document.createElement('div');top.className='q-top';const nm=document.createElement('span');nm.className='q-name';nm.textContent=f.name;const mt=document.createElement('span');mt.className='q-meta';mt.textContent=fmt(f.size);const cb=document.createElement('button');cb.type='button';cb.className='btn-sm';cb.textContent='Cancel';top.append(nm,mt,cb);const pg=document.createElement('progress');pg.max=Math.max(f.size,1);pg.value=0;const st=document.createElement('div');st.className='q-status';st.textContent='Uploading... 0%';it.append(top,pg,st);q.prepend(it);")
          .append("cb.addEventListener('click',()=>{can=true;ac.abort();cb.disabled=true;});")
          .append("try{let off=0,tot=f.size;do{const end=Math.min(off+CHUNK,tot),ch=f.slice(off,end),last=end>=tot,qs=new URLSearchParams({dir:dir,name:f.name,uploadId:id,offset:String(off),total:String(tot),done:last?'1':'0'});const r=await fetch('/__api/upload?'+qs,{method:'POST',body:ch,signal:ac.signal});const d=await r.json().catch(()=>({}));if(!r.ok||!d.ok)throw new Error(d.error||('HTTP '+r.status));off=end;pg.value=tot===0?1:off;st.textContent=last?('Uploaded as '+(d.savedName||f.name)):('Uploading... '+Math.round((off/tot)*100)+'%');if(last){st.classList.add('ok');cb.remove();okCnt++;}}while(off<tot);}catch(e){cb.remove();if(can){st.textContent='Cancelled';fetch('/__api/upload?'+new URLSearchParams({dir:dir,uploadId:id,cancel:'1'}),{method:'POST'}).catch(()=>{});}else{st.classList.add('err');st.textContent='Failed: '+(e&&e.message?e.message:'Network error');}}finally{active--;if(active===0&&okCnt>0)setTimeout(()=>location.reload(),600);}}")
          .append("function go(fl){(async()=>{for(const f of Array.from(fl||[]))await up(f);})();}")
          .append("pb.addEventListener('click',e=>{e.stopPropagation();fi.click();});dz.addEventListener('click',()=>fi.click());fi.addEventListener('change',()=>{go(fi.files);fi.value='';});dz.addEventListener('dragover',e=>{e.preventDefault();dz.classList.add('dragover');});dz.addEventListener('dragleave',()=>dz.classList.remove('dragover'));dz.addEventListener('drop',e=>{e.preventDefault();dz.classList.remove('dragover');if(e.dataTransfer&&e.dataTransfer.files)go(e.dataTransfer.files);});")
          .append("})();\n</script>\n");
    }
    sb.append("</body>\n</html>\n");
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
