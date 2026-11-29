#!/system/bin/sh
# S20Remote 通用开机脚本（Magisk service.d，root 环境执行）
# 适用：Android 6.0 (API 23) ~ Android 16 (API 36)
#       三星 / 乐视 / 小米 / 华为 / 其它 AOSP ROM 通用
#
# 职责：
#   1) 等开机完成后，按 App 配置尝试自动解锁（失败不影响服务启动）
#   2) 按 SDK 选正确命令拉起 MainService，带重试兜底
#
# 跨版本差异处理（"通用"的核心）：
#   a) PIN 配置路径：API23 在 CE 区 /data/data，API24+ 在 DE 区 /data/user_de/0
#      -> 三处路径都探测，DE 优先，兼容升级未迁移
#   b) 启动命令：API26+ 用 am start-foreground-service；API23~25 用 am startservice
#      -> 按 ro.build.version.sdk 分支
#   c) 存活判据：dumpsys activity services + 端口双判据
#      -> 避开乐视 EUI 上 pidof 忽略参数恒真的 ROM bug
#   d) 锁屏检测：dumpsys trust + dumpsys window 双判据
#   e) 分辨率：wm size 动态获取，非法值回退 1080x2400
#   f) 端口：从配置读 httpPort，默认 8999（用户改过端口也适用）
#   g) 开机等待：sys.boot_completed + 240s 超时兜底
#
# 诊断日志：/data/local/tmp/s20remote-boot.log（每次开机覆盖）
# 如需静默，把 log() 函数体改为 ":"

PKG="com.s20.remote"
COMP="com.s20.remote/.service.MainService"
DEFAULT_PORT="8999"
UNLOCK_MAX=8
START_RETRY=15
LOG="/data/local/tmp/s20remote-boot.log"

log() { echo "[s20remote] $*" >> "$LOG" 2>/dev/null; }
: > "$LOG" 2>/dev/null

# ---------- 1. 定位配置文件（DE 优先，CE 兜底）----------
CFG=""
for p in \
  "/data/user_de/0/$PKG/shared_prefs/s20_remote.xml" \
  "/data/user/0/$PKG/shared_prefs/s20_remote.xml" \
  "/data/data/$PKG/shared_prefs/s20_remote.xml"; do
  if [ -f "$p" ]; then CFG="$p"; break; fi
done

# getcfg <key> <string|int|bool>
# SharedPreferences XML: string 是 <string name="k">v</string>，int/bool 是 value="v" 属性
getcfg() {
  [ -z "$CFG" ] && return 1
  if [ "$2" = "string" ]; then
    sed -n "s/.*name=\"$1\">\([^<]*\)<.*/\1/p" "$CFG" 2>/dev/null | head -1
  else
    sed -n "s/.*name=\"$1\"[^>]*value=\"\([^\"]*\)\".*/\1/p" "$CFG" 2>/dev/null | head -1
  fi
}

UNLOCK_PIN=$(getcfg unlockPin string)
UNLOCK_ENABLED=$(getcfg unlockEnabled bool)
[ -z "$UNLOCK_ENABLED" ] && UNLOCK_ENABLED="true"
HTTP_PORT=$(getcfg httpPort int)
[ -z "$HTTP_PORT" ] && HTTP_PORT="$DEFAULT_PORT"

# ---------- 2. 自动解锁 ----------
is_locked() {
  dumpsys trust 2>/dev/null | grep -q 'deviceLocked=1' && return 0
  dumpsys window 2>/dev/null | grep -qE 'mDreamingLockscreen=true|mShowingLockscreen=true' && return 0
  return 1
}

auto_unlock() {
  [ "$UNLOCK_ENABLED" = "false" ] && { log "unlock disabled by config"; return 0; }
  [ -z "$UNLOCK_PIN" ] && { log "no PIN configured, skip unlock"; return 0; }
  i=0
  while [ $i -lt $UNLOCK_MAX ]; do
    if ! is_locked; then log "already unlocked"; return 0; fi
    i=$((i+1))
    input keyevent 26 >/dev/null 2>&1
    sleep 1
    SIZE=$(wm size 2>/dev/null | grep -o '[0-9]*x[0-9]*' | head -1)
    W=${SIZE%%x*}; H=${SIZE##*x}
    case "$W" in ''|*[!0-9]*) W=1080;; esac
    case "$H" in ''|*[!0-9]*) H=2400;; esac
    Y1=$((H*3/4)); Y2=$((H*3/10))
    input swipe $((W/2)) $Y1 $((W/2)) $Y2 300 >/dev/null 2>&1
    sleep 1
    # 分步检测①：滑动解锁/无 PIN 机器，上滑即解锁，不输 PIN
    if ! is_locked; then log "unlocked by swipe at round $i (no PIN needed)"; return 0; fi
    # 输入 PIN 后先看是否自动提交
    input text "$UNLOCK_PIN" >/dev/null 2>&1
    sleep 1
    # 分步检测②：PIN 自动提交型 ROM
    if ! is_locked; then log "unlocked after PIN at round $i"; return 0; fi
    # 分步检测③：需确认型 ROM（乐视等），补 ENTER 等同点"确定"
    input keyevent 66 >/dev/null 2>&1
    sleep 2
    if ! is_locked; then log "unlocked after ENTER at round $i"; return 0; fi
  done
  log "unlock failed after $UNLOCK_MAX rounds (service still starts)"
  return 1
}

# ---------- 3. 服务存活判据 ----------
svc_ok() {
  dumpsys activity services "$PKG" 2>/dev/null | grep -q 'MainService' && return 0
  netstat -tln 2>/dev/null | grep -q ":$HTTP_PORT " && return 0
  return 1
}

# ---------- 4. 启动命令（按 SDK 分支）----------
start_svc() {
  if [ "$SDK" -ge 26 ]; then
    am start-foreground-service --user 0 -n "$COMP" >/dev/null 2>&1
  else
    am startservice --user 0 -n "$COMP" >/dev/null 2>&1
  fi
}

# ---------- 5. 主流程（后台执行，不阻塞 service.d）----------
(
  t=0
  until [ "$(getprop sys.boot_completed 2>/dev/null)" = "1" ]; do
    sleep 2
    t=$((t+2))
    if [ $t -ge 240 ]; then log "boot_completed timeout, continue anyway"; break; fi
  done
  sleep 5

  SDK=$(getprop ro.build.version.sdk 2>/dev/null)
  [ -z "$SDK" ] && SDK=23
  if [ "$SDK" -ge 26 ]; then CMD="start-foreground-service"; else CMD="startservice"; fi
  BRAND=$(getprop ro.product.brand 2>/dev/null)
  MODEL=$(getprop ro.product.model 2>/dev/null)
  REL=$(getprop ro.build.version.release 2>/dev/null)
  log "device: brand=$BRAND model=$MODEL android=$REL sdk=$SDK"
  log "config: ${CFG:-none} port=$HTTP_PORT unlockEnabled=$UNLOCK_ENABLED cmd=$CMD"

  auto_unlock

  j=0
  while [ $j -lt $START_RETRY ]; do
    if svc_ok; then log "service already running"; break; fi
    start_svc
    log "start attempt $((j+1))"
    sleep 4
    j=$((j+1))
  done

  if svc_ok; then log "RESULT: service running OK"; else log "RESULT: service NOT detected"; fi
) &
