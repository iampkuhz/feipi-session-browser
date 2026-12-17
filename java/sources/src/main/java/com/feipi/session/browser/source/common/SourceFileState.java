package com.feipi.session.browser.source.common;

import com.feipi.session.browser.source.spi.SourcePathOps;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

/**
 * 一次不跟随软链接的文件快照。未验证的卷或粗粒度状态时间需要实际读回内容。
 *
 * @param device 设备号
 * @param inode 文件编号
 * @param size 字节数
 * @param modified 完整修改时间
 * @param changed 完整状态变化时间
 * @param fallback 不能信任元数据时的内容摘要
 */
record SourceFileState(
    long device, long inode, long size, FileTime modified, FileTime changed, String fallback) {
  static SourceFileState read(Path path) throws IOException {
    try {
      return readUnix(path);
    } catch (UnsupportedOperationException unsupported) {
      var basic =
          Files.readAttributes(
              path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!basic.isRegularFile())
        throw new IOException("Expected regular source file", unsupported);
      return new SourceFileState(
          0,
          0,
          basic.size(),
          basic.lastModifiedTime(),
          basic.creationTime(),
          SourcePathOps.computeSha256(path));
    }
  }

  private static SourceFileState readUnix(Path path) throws IOException {
    var attributes =
        Files.readAttributes(
            path,
            "unix:dev,ino,size,lastModifiedTime,ctime,isRegularFile",
            LinkOption.NOFOLLOW_LINKS);
    if (!Boolean.TRUE.equals(attributes.get("isRegularFile"))) {
      throw new IOException("Expected regular source file");
    }
    var changed = (FileTime) attributes.get("ctime");
    long device = ((Number) attributes.get("dev")).longValue();
    long inode = ((Number) attributes.get("ino")).longValue();
    boolean reliable =
        device != 0 && inode != 0 && changed.toInstant().getNano() % 1000000 != 0 && isApfs(path);
    return new SourceFileState(
        device,
        inode,
        (long) attributes.get("size"),
        (FileTime) attributes.get("lastModifiedTime"),
        changed,
        reliable ? "" : SourcePathOps.computeSha256(path));
  }

  private static boolean isApfs(Path path) {
    try {
      return "apfs".equalsIgnoreCase(Files.getFileStore(path).type());
    } catch (IOException unavailable) {
      return false;
    }
  }

  boolean stillCurrent(Path path) {
    try {
      return equals(read(path));
    } catch (IOException unavailable) {
      return false;
    }
  }
}
