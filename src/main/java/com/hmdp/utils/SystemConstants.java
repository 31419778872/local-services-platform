package com.hmdp.utils;

public class SystemConstants {
    // 上传目录：优先 -Dhmdp.upload.dir，其次环境变量 HMDP_UPLOAD_DIR，默认保留原 Windows 路径
    public static final String IMAGE_UPLOAD_DIR = resolveUploadDir();
    public static final String USER_NICK_NAME_PREFIX = "user_";
    public static final int DEFAULT_PAGE_SIZE = 5;
    public static final int MAX_PAGE_SIZE = 10;

    private static String resolveUploadDir() {
        String dir = System.getProperty("hmdp.upload.dir");
        if (dir == null || dir.isEmpty()) {
            dir = System.getenv("HMDP_UPLOAD_DIR");
        }
        return (dir == null || dir.isEmpty()) ? "D:\\nginx-1.18.0\\html\\hmdp\\imgs\\" : dir;
    }
}