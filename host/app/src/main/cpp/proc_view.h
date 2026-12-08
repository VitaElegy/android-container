/* /proc 虚拟视图：把宿主路径前缀从 maps/mounts/mountinfo 中消掉。
 *
 * 本文件的可移植部分（规则、匹配、逐行重写、sink 流式输出）不依赖 Android，
 * 由 scripts/selftest_proc_view.py 在 macOS/Linux 上直接编译测试；
 * fd 合成（memfd）只在 Android/Linux 上编译。
 *
 * 约束：hook 上下文里不做大块堆分配，逐行 8 KiB 栈缓冲 + sink 输出。
 */
#ifndef CONTAINER_PROC_VIEW_H
#define CONTAINER_PROC_VIEW_H

#include <stddef.h>

#define PROC_VIEW_PATH_MAX 4096
#define PROC_VIEW_LINE_MAX 8192

enum {
    PROC_VIEW_NONE = 0,
    PROC_VIEW_MAPS = 1,
    PROC_VIEW_MOUNTS = 2,
    PROC_VIEW_MOUNTINFO = 3,
};

typedef struct {
    char host_root[PROC_VIEW_PATH_MAX];       /* /data/user/0/<host>/guests/<pkg> */
    char host_root_alias[PROC_VIEW_PATH_MAX]; /* /data/data/<host>/guests/<pkg> */
    char host_data[PROC_VIEW_PATH_MAX];       /* /data/user/0/<host> */
    char host_data_alias[300];               /* /data/data/<host> */
    char host_pkg[256];
    char guest_canonical[PROC_VIEW_PATH_MAX]; /* /data/user/<u>/<guest> */
    char guest_pkg[256];
    char guest_apk_dir[PROC_VIEW_PATH_MAX];   /* /data/app/~~<h>/<guest>-<h> */
} proc_view_rules;

typedef int (*proc_view_sink)(void *ctx, const char *data, size_t len);
typedef long (*proc_view_source)(void *ctx, char *buf, size_t cap);

/* 从 host_root 推导 host_data/host_pkg/guest_apk_dir。返回 0 成功。 */
int proc_view_configure(const char *host_root, const char *host_root_alias,
                        const char *guest_canonical, const char *guest_pkg);

const proc_view_rules *proc_view_current(void);

/* 复用 maps 规则改写单条路径（dl_iterate_phdr/solist 用）；返回 1 表示已改写。 */
int proc_view_rewrite_path(const char *path, char *out, size_t cap);

/* pid 由调用方给出，便于宿主侧单测；proc_view_kind() 用 getpid()。 */
int proc_view_kind_for(const char *path, long pid);
int proc_view_kind(const char *path);

/* 流式重写：source 每次返回 >0 字节 / 0 EOF / -1 错误；0 成功，-1 失败。 */
int proc_view_pump(int kind, proc_view_source source, void *source_ctx,
                   const proc_view_rules *rules, proc_view_sink sink, void *ctx);

/* 便捷入口：把整段内存当作输入。 */
int proc_view_stream(int kind, const char *in, size_t in_len,
                     const proc_view_rules *rules, proc_view_sink sink, void *ctx);

/* Project a kernel readlink result only for this process's /proc fd links. */
const char *proc_view_fd_target_for(const char *path, const char *target, long pid);

#if defined(__linux__)
/* 合成 fd；失败返回 -1 并置 errno。只接受只读打开。 */
int proc_view_open(int kind, const char *path, int flags);
#endif

#endif /* CONTAINER_PROC_VIEW_H */
