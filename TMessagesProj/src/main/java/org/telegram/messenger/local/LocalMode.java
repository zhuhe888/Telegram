package org.telegram.messenger.local;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.net.Uri;
import android.text.InputType;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Toast;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.support.LongSparseIntArray;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.SelectAnimatedEmojiDialog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
    import java.util.Locale;
    import java.util.concurrent.CountDownLatch;
    import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.security.MessageDigest;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 本地离线模式中央工具类（设计文档 LOCAL-MODE-DESIGN §0 / §2 / §4 / §5）。
 * 造号、造人、造群、发消息、id 分配全部收口在此，其余文件只留「一行拦截」。
 * 仅对 UserConfig.isLocalMode() 为真的账号位生效（定版：slot 0，见 §0）。
 * 元数据（id 计数、发言人选择）一律放 SharedPreferences，不进 cache4.db（§0 / R3）。
 *
 * 定稿说明（2026-11-30）：全部 API 签名已按 VERIFIED-20261130.md 对着
 * 13.3.1 源码原文核实（src-check/），草稿中的对应 TODO 已落实删除；
 * 仍未决的点集中记在同目录 REMAINING-TODO.md。
 */
public class LocalMode {

    // §2.3 本地保留 id 段：真实 user id < 2^33，9*10^12 高出三个数量级，
    // 且天然避开 777000 / 333000 / 42777 / 2666000 / 489000 / 489001 /
    // 1271266957 / 708513 等全部系统保留 id。
    public static final long LOCAL_ID_BASE = 9_000_000_000_000L;
    public static final long LOCAL_SELF_ID = LOCAL_ID_BASE + 1;
    private static final long USER_SEQ_START = 1000;
    private static final long CHAT_SEQ_START = 1;

    private static final String KEY_NEXT_USER_SEQ = "local_next_user_seq";
    private static final String KEY_NEXT_CHAT_SEQ = "local_next_chat_seq";
    private static final String KEY_SPEAKER_PREFIX = "local_speaker_";
    // round4：演示种子一次性清理标记。旧版首装铺的种子人/群按固定 id
    // 清掉（见 cleanupDemoSeedsOnce）；新装不再铺种子，标记落下后
    // 用户自己新建的联系人即使拿到同段 id 也永不被清。
    private static final String KEY_DEMO_SEED_CLEANED = "local_demo_seed_cleaned_v1";

    private static final HashMap<Integer, LocalMode> instances = new HashMap<>();

    private final int currentAccount;
    // §4.4 / R2：对话内消息 id 计数缓存（key = dialogId）。
    // 首次为某对话分配 id 时以库内 getDialogMaxMessageId 为准，之后走缓存单调递增。
    private final HashMap<Long, Integer> dialogLastMid = new HashMap<>();
    private final Object midLock = new Object();

    private LocalMode(int account) {
        currentAccount = account;
    }

    public static LocalMode getInstance(int account) {
        synchronized (instances) {
            LocalMode instance = instances.get(account);
            if (instance == null) {
                instance = new LocalMode(account);
                instances.put(account, instance);
            }
            return instance;
        }
    }

    /** 所有守卫的唯一判定口（按账号取，R10：禁止写成全局静态状态）。 */
    public static boolean isLocalMode(int account) {
        return UserConfig.getInstance(account).isLocalMode();
    }

    private SharedPreferences getPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("localmode" + currentAccount, Context.MODE_PRIVATE);
    }

    private int nowSec() {
        return ConnectionsManager.getInstance(currentAccount).getCurrentTime();
    }

    // UserConfig.getClientUserId() 已核实存在（UserConfig.java L244，public long）。
    public long selfId() {
        return UserConfig.getInstance(currentAccount).getClientUserId();
    }

    // ------------------------------------------------------------------
    // §1.2 种号：LaunchActivity.onCreate 在 postInitApplication() 之后、
    // 激活分流之前调用。幂等：slot 已激活则什么都不做（绝不覆盖真账号）。
    // ------------------------------------------------------------------
    public static void ensureSeeded(int account) {
        UserConfig userConfig = UserConfig.getInstance(account);
        if (userConfig.isClientActivated()) {
            // 已种过（重启读回）或用户已在该位真登录：直接返回。
            // 区分靠 local_mode 标记：已激活但无标记 = 真账号，绝不动。
            // round2-a：本地 self 有两份拷贝——UserConfig.currentUser
            // （prefs "user" 串反序列化，设置页读它）与库里 users 行
            // （资料页经 MessagesController 内存表读它）。旧版改资料只
            // 写库 + saveConfig(false)，而 saveConfig(false) 不写 "user"
            // 串（UserConfig.saveConfig 仅 withFile=true 时写），prefs
            // 永远停在种号快照；重启 postInit 把旧快照放进内存表、
            // 库里新行 fromCache 被丢弃，改好的资料整份回退（"有时
            // 重置"），且旧 access_hash==0 自愈还会每启把旧快照
            // putUsersAndChats 覆盖回库。启动时以库行为准对账合并，
            // 两处收敛到同一对象并回写 prefs+库，见 reconcileSelfUser。
            if (userConfig.isLocalMode()) {
                getInstance(account).reconcileSelfUser();
                // round4：老用户一次性清掉演示种子人/群（只删种子 id，
                // 用户自建联系人/群/消息不动），标记防重复。
                getInstance(account).cleanupDemoSeedsOnce();
            }
            if (userConfig.isLocalMode()) {
                getInstance(account).ensureIconSeededAsync();
            }
            return;
        }
        TLRPC.TL_user self = new TLRPC.TL_user();
        self.id = LOCAL_SELF_ID;
        self.first_name = "我";
        self.last_name = "";
        self.self = true;
        self.contact = false;
        self.mutual_contact = false;
        // 头像走 AvatarDrawable 按名字生成彩色圆，与官方无头像用户一致（§2.2）。
        self.photo = new TLRPC.TL_userProfilePhotoEmpty();
        TLRPC.TL_userStatusOnline status = new TLRPC.TL_userStatusOnline();
        status.expires = Integer.MAX_VALUE;
        self.status = status;
        self.premium = false;
        // phase2：非零 access_hash 是头像渲染的前提（见 ensureSeeded 注释）。
        self.access_hash = self.id;
        fixUserFlags(self);

        userConfig.setCurrentUser(self);
        // localMode 字段与 setLocalMode 由 UserConfig 定稿编辑提供（见 EDITS.md 第 1 节）。
        userConfig.setLocalMode(true);
        userConfig.saveConfig(true);
        // postInit 已对 currentUser 做过一次 putUser，但种号发生在 postInit 之后，需补这一刀（§1.2 第 3 步）。
        MessagesController.getInstance(account).putUser(self, true);
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(self);
        // putUsersAndChats(List, List, boolean, boolean) 已核实（MessagesStorage.java L11480）；
        // 按定稿口径传空集合不传 null（内部判空亦可容忍 null，见 VERIFIED）。
        MessagesStorage.getInstance(account).putUsersAndChats(users, new ArrayList<>(), true, false);
        // round4：不再预添加演示联系人/群聊，冷启动就是空列表，
        // 内容全由用户自己建。清理标记同时落下：本机从未铺过种子，
        // 之后新建联系人拿到的同段 id 不是种子，永不被清理逻辑碰。
        getInstance(account).getPrefs().edit()
                .putBoolean(KEY_DEMO_SEED_CLEANED, true).commit();
        getInstance(account).ensureIconSeededAsync();
    }

    // ------------------------------------------------------------------
    // round2-a：self 单一真身收口。改资料的每次落盘都经 syncSelfUser：
    // 同一对象同时进 MessagesController 内存表（资料页读）、
    // UserConfig.currentUser（设置页读）并 saveConfig(true) 写回
    // prefs "user" 串（saveConfig(false) 不写该串，是旧版重启回退
    // 的根因）。库行由调用方 putUsersAndChats 写同一对象。
    // ------------------------------------------------------------------
    public void syncSelfUser(TLRPC.User user) {
        if (user == null || user.id != selfId()) {
            return;
        }
        user.self = true;
        user.min = false;
        user.deleted = false;
        if (user.access_hash == 0) {
            user.access_hash = user.id;
        }
        fixUserFlags(user);
        UserConfig userConfig = UserConfig.getInstance(currentAccount);
        userConfig.setCurrentUser(user);
        // withFile=true 才把 currentUser 序列化进 prefs "user"。
        userConfig.saveConfig(true);
        // force=true：同对象原地改名时 putUser 旧版早退，用户名索引
        // 不刷新；强制走一遍重建索引（旧用户名键残留指向同一对象，
        // 无害）。异对象时内部还会再 setCurrentUser+saveConfig(true)。
        MessagesController.getInstance(currentAccount).putUser(user, false, true);
    }

    // round2-a：启动对账。改资料历来必写库、只偶尔写 prefs，故库行
    // 恒不旧于 prefs 快照，以库行为准；仅补库行缺失且本地表单无法
    // 清空的字段（first_name/photo/access_hash/status），username/
    // phone/last_name/emoji_status 可被表单清空，绝不从旧快照复活。
    // 对账后内存表、currentUser、prefs、库行四处同一份，重启不丢。
    // ensureSeeded 在 LaunchActivity.onCreate（UI 线程、对话加载前）
    // 调用，getUserSync 单行查询短暂等 storageQueue 可接受；全程
    // try/catch，对账失败保持现状绝不挡进主界面。
    private void reconcileSelfUser() {
        try {
            UserConfig userConfig = UserConfig.getInstance(currentAccount);
            TLRPC.User configSelf = userConfig.getCurrentUser();
            if (configSelf == null) {
                return;
            }
            TLRPC.User dbSelf = MessagesStorage.getInstance(currentAccount)
                    .getUserSync(configSelf.id);
            TLRPC.User winner = dbSelf != null ? dbSelf : configSelf;
            if (winner != configSelf) {
                if ((winner.first_name == null || winner.first_name.trim().length() == 0)
                        && configSelf.first_name != null
                        && configSelf.first_name.trim().length() > 0) {
                    winner.first_name = configSelf.first_name;
                }
                boolean winnerPhotoEmpty = winner.photo == null
                        || winner.photo instanceof TLRPC.TL_userProfilePhotoEmpty;
                boolean configPhotoReal = configSelf.photo != null
                        && !(configSelf.photo instanceof TLRPC.TL_userProfilePhotoEmpty);
                if (winnerPhotoEmpty && configPhotoReal) {
                    winner.photo = configSelf.photo;
                }
            }
            if (winner.first_name == null) {
                winner.first_name = "";
            }
            if (winner.last_name == null) {
                winner.last_name = "";
            }
            if ((winner.first_name.trim().length() == 0)
                    && winner.last_name.trim().length() > 0) {
                winner.first_name = winner.last_name.trim();
                winner.last_name = "";
            }
            if (winner.photo == null) {
                winner.photo = new TLRPC.TL_userProfilePhotoEmpty();
            }
            // round2 合并裁决（A×B）：A 原版每启无条件刷 self 为在线
            // （种号口径），但 round2-b 起 self 在线状态可由用户改
            // （最近曾上线/离线分钟数，落库+prefs），无条件刷会把
            // 用户设的状态每次冷启动冲回在线。故仅 status 缺失
            // （老数据无 FLAG_6）时补在线，已设值原样保留。
            if (winner.status == null) {
                TLRPC.TL_userStatusOnline status = new TLRPC.TL_userStatusOnline();
                status.expires = Integer.MAX_VALUE;
                winner.status = status;
            }
            if (winner.username != null
                    && (winner.usernames == null || winner.usernames.isEmpty())) {
                if (winner.usernames == null) {
                    winner.usernames = new ArrayList<>();
                }
                TLRPC.TL_username entry = new TLRPC.TL_username();
                entry.username = winner.username;
                entry.active = true;
                entry.editable = true;
                winner.usernames.add(entry);
            }
            syncSelfUser(winner);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(winner);
            MessagesStorage.getInstance(currentAccount)
                    .putUsersAndChats(users, new ArrayList<>(), true, false);
        } catch (Exception ignored) {
            // 对账失败保持现状，下次启动再试。
        }
    }

    // round4：一次性清理旧版演示种子。种子 id 是固定的——旧版首装
    // 种号后立刻铺种子，三人是 user 段头三个 id（BASE+1000/1001/
    // 1002），演示群是 chat 段头一个 id（BASE+1）；用户自建联系人/
    // 群的 id 恒在这之后，绝不误伤。双保险：id 计数器还没越过种子
    // 段（说明本机从未铺过种子）时只落标记、不删任何东西，之后
    // 新建联系人拿到同段 id 也不会被清。清理内容：种子私聊与演示
    // 群对话（含消息，走官方 deleteDialog 本地落库+内存移除）、
    // 联系人名单、发言人选择残留、用户自建群成员名单里的种子人。
    // 自己账号与用户数据不动；失败不许影响进主界面，标记先落防
    // 重复执行（删一半下次也不重删用户后来同 id 的数据）。
    private void cleanupDemoSeedsOnce() {
        try {
            SharedPreferences prefs = getPrefs();
            if (prefs.getBoolean(KEY_DEMO_SEED_CLEANED, false)) {
                return;
            }
            long nextUserSeq = prefs.getLong(KEY_NEXT_USER_SEQ, USER_SEQ_START);
            long nextChatSeq = prefs.getLong(KEY_NEXT_CHAT_SEQ, CHAT_SEQ_START);
            prefs.edit().putBoolean(KEY_DEMO_SEED_CLEANED, true).commit();
            boolean seedsExisted = nextUserSeq > USER_SEQ_START + 2
                    || nextChatSeq > CHAT_SEQ_START;
            if (!seedsExisted) {
                return;
            }
            final long[] seedUserIds = {
                    LOCAL_ID_BASE + USER_SEQ_START,
                    LOCAL_ID_BASE + USER_SEQ_START + 1,
                    LOCAL_ID_BASE + USER_SEQ_START + 2};
            final long seedChatId = LOCAL_ID_BASE + CHAT_SEQ_START;
            MessagesController controller = MessagesController.getInstance(currentAccount);
            // 对话+消息：官方删对话入口，本地模式已落库并通知 UI。
            for (long seedUserId : seedUserIds) {
                controller.deleteDialog(seedUserId, 0);
            }
            controller.deleteDialog(-seedChatId, 0);
            // 联系人名单：删 contacts 表行并刷新联系人页内存名单。
            ArrayList<Long> seedUidList = new ArrayList<>();
            for (long seedUserId : seedUserIds) {
                seedUidList.add(seedUserId);
            }
            MessagesStorage.getInstance(currentAccount).deleteContacts(seedUidList);
            ContactsController.getInstance(currentAccount).loadContacts(true, 0);
            // 内存里的种子 user 摘掉联系人标志并落盘，搜索/资料页
            // 不再把他们当联系人（user 行保留，用户群历史署名不崩）。
            ArrayList<TLRPC.User> seedUsers = new ArrayList<>();
            for (long seedUserId : seedUserIds) {
                TLRPC.User seedUser = controller.getUser(seedUserId);
                if (seedUser != null && (seedUser.contact || seedUser.mutual_contact)) {
                    seedUser.contact = false;
                    seedUser.mutual_contact = false;
                    fixUserFlags(seedUser);
                    seedUsers.add(seedUser);
                }
            }
            if (!seedUsers.isEmpty()) {
                MessagesStorage.getInstance(currentAccount)
                        .putUsersAndChats(seedUsers, new ArrayList<>(), true, false);
            }
            // 发言人选择残留：种子对话的 speaker 记录一并清掉。
            SharedPreferences.Editor editor = prefs.edit();
            for (long seedUserId : seedUserIds) {
                editor.remove(KEY_SPEAKER_PREFIX + seedUserId);
            }
            editor.remove(KEY_SPEAKER_PREFIX + (-seedChatId));
            editor.apply();
            // 用户自建群成员名单摘种子人：后台逐群读 ChatFull 摘除
            // 后落盘（只动成员名单，群与消息原样保留）。chat 段 id
            // 从种子群之后逐个试，上限防计数器异常时死循环。
            final long maxChatSeq = Math.min(nextChatSeq, CHAT_SEQ_START + 501);
            new Thread(() -> {
                try {
                    for (long seq = CHAT_SEQ_START + 1; seq < maxChatSeq; seq++) {
                        long chatId = LOCAL_ID_BASE + seq;
                        TLRPC.ChatFull chatFull = MessagesStorage
                                .getInstance(currentAccount)
                                .loadChatInfo(chatId, false, new CountDownLatch(1), false, false);
                        if (chatFull == null || chatFull.participants == null
                                || chatFull.participants.participants == null) {
                            continue;
                        }
                        boolean changed = false;
                        Iterator<TLRPC.ChatParticipant> it =
                                chatFull.participants.participants.iterator();
                        while (it.hasNext()) {
                            long memberId = it.next().user_id;
                            for (long seedUserId : seedUserIds) {
                                if (memberId == seedUserId) {
                                    it.remove();
                                    changed = true;
                                    break;
                                }
                            }
                        }
                        if (changed) {
                            chatFull.participants_count =
                                    chatFull.participants.participants.size();
                            MessagesStorage.getInstance(currentAccount)
                                    .updateChatInfo(chatFull, false);
                            TLRPC.Chat chat = MessagesController
                                    .getInstance(currentAccount).getChat(chatId);
                            if (chat != null) {
                                chat.participants_count = chatFull.participants_count;
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // 成员摘除失败不影响主清理结果。
                }
            }).start();
        } catch (Exception ignored) {
            // 清理失败保持现状，绝不挡进主界面。
        }
    }

    // ------------------------------------------------------------------
    // §2.4 flags 存在位收口：TL_user.serializeToStream 只自动回写布尔位
    // （self=FLAG_10、contact=FLAG_11、premium=FLAG_28 等），存在位不自动补。
    // 漏置 = 存库重读后 first_name / photo / status / emoji_status 静默丢失。
    // 所有造人路径必经此函数。
    // ------------------------------------------------------------------
    public static void fixUserFlags(TLRPC.User user) {
        if (user == null) {
            return;
        }
        int flags = user.flags;
        if (user.access_hash != 0) {
            flags |= 1; // FLAG_0 access_hash
        } else {
            flags &= ~1;
        }
        if (user.first_name != null) {
            flags |= 1 << 1; // FLAG_1 first_name
        } else {
            flags &= ~(1 << 1);
        }
        if (user.last_name != null) {
            flags |= 1 << 2; // FLAG_2 last_name
        } else {
            flags &= ~(1 << 2);
        }
        if (user.username != null) {
            flags |= 1 << 3; // FLAG_3 username
        } else {
            flags &= ~(1 << 3);
        }
        if (user.phone != null) {
            flags |= 1 << 4; // FLAG_4 phone
        } else {
            flags &= ~(1 << 4);
        }
        if (user.photo != null) {
            flags |= 1 << 5; // FLAG_5 photo
        } else {
            flags &= ~(1 << 5);
        }
        if (user.status != null) {
            flags |= 1 << 6; // FLAG_6 status
        } else {
            flags &= ~(1 << 6);
        }
        if (user.emoji_status != null) {
            flags |= 1 << 30; // FLAG_30 emoji_status（§6.1，存在位，必须手工置）
        } else {
            flags &= ~(1 << 30);
        }
        user.flags = flags;
    }

    // ------------------------------------------------------------------
    // §2.3 本地 id 分配：计数器存 prefs，重启不回退、永不与真实 id 相撞。
    // user 段从 BASE+1000 起，chat 段从 BASE+1 起（符号即命名空间：
    // user 对话 id 取 +userId、群对话 id 取 -chatId，官方亦如此）。
    // ------------------------------------------------------------------
    public synchronized long nextLocalUserId() {
        SharedPreferences prefs = getPrefs();
        long seq = prefs.getLong(KEY_NEXT_USER_SEQ, USER_SEQ_START);
        prefs.edit().putLong(KEY_NEXT_USER_SEQ, seq + 1).commit();
        return LOCAL_ID_BASE + seq;
    }

    public synchronized long nextLocalChatId() {
        SharedPreferences prefs = getPrefs();
        long seq = prefs.getLong(KEY_NEXT_CHAT_SEQ, CHAT_SEQ_START);
        prefs.edit().putLong(KEY_NEXT_CHAT_SEQ, seq + 1).commit();
        return LOCAL_ID_BASE + seq;
    }

    // ------------------------------------------------------------------
    // §5.3 发言人选择：Map<dialogId, fromUserId> 存 prefs，默认 self。
    // ------------------------------------------------------------------
    public void setSpeaker(long dialogId, long userId) {
        getPrefs().edit().putLong(KEY_SPEAKER_PREFIX + dialogId, userId).commit();
    }

    public long getSpeaker(long dialogId) {
        return getPrefs().getLong(KEY_SPEAKER_PREFIX + dialogId, selfId());
    }

    // ------------------------------------------------------------------
    // §4.2 最小闭环：造联系人。顺序不可反（R7）：
    // 先 putUser 入内存 -> 入库 -> 登记联系人 -> loadContacts 刷新名单。
    // processLoadedContacts 会剔除 MessagesController 里查不到的 user。
    // emojiStatusDocId != 0 时才置 emoji_status；按 §6.3 硬限制，该 document
    // 必须已在本地缓存（第三步解析导入），否则图标位空白（星标不受影响）。
    // ------------------------------------------------------------------
    public long addLocalContact(String name, boolean premium, long emojiStatusDocId) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = nextLocalUserId();
        user.first_name = name;
        user.last_name = "";
        user.contact = true;
        user.mutual_contact = true;
        user.deleted = false; // R8：私聊打开校验
        user.photo = new TLRPC.TL_userProfilePhotoEmpty();
        TLRPC.TL_userStatusOnline status = new TLRPC.TL_userStatusOnline();
        status.expires = Integer.MAX_VALUE;
        user.status = status;
        user.premium = premium;
        // phase2：非零 access_hash 是头像渲染的前提（ImageLocation.getForUser
        // 对 access_hash==0 直接判空）；本地 id 本身即唯一值，请求有总闸不外发。
        user.access_hash = user.id;
        if (emojiStatusDocId != 0) {
            // 注意（第五步未决项 R-2）：置位前应校验 document 已在本地缓存
            // （§6.3 应对②），校验入口未定，本期先按调用方保证。
            TLRPC.TL_emojiStatus emojiStatus = new TLRPC.TL_emojiStatus();
            emojiStatus.document_id = emojiStatusDocId;
            user.emoji_status = emojiStatus;
        }
        fixUserFlags(user);

        MessagesController.getInstance(currentAccount).putUser(user, false);
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(user);
        MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, new ArrayList<>(), true, false);

            TLRPC.TL_contact contact = new TLRPC.TL_contact();
            contact.user_id = user.id;
            contact.mutual = true;
            ArrayList<TLRPC.TL_contact> contacts = new ArrayList<>();
        contacts.add(contact);
        // putContacts(ArrayList<TL_contact>, boolean) 已核实（MessagesStorage.java L8598）；
        // ContactsController 无 putContacts，落盘一律走 storage（VERIFIED UI 侧补核）。
        MessagesStorage.getInstance(currentAccount).putContacts(contacts, false);
        // loadContacts(boolean, long) 已核实（ContactsController.java L1508）。
        ContactsController.getInstance(currentAccount).loadContacts(true, 0);
        // phase1 第一验收项：新建联系人立刻在对话列表显示（空对话，
        // 库 + 内存同步）。放在造人入口内，所有调用方自动受益。
        ensureDialog(user.id);
        return user.id;
    }

    // fix-call-arg：新建联系人表单（名字/用户名/手机号）入口。
    // 原补丁 showAddContactDialog 按此签名调用，但只有
    // (String, boolean, long) 版，编译不过；补重载：先造联系人，
    // 再走 updateUserProfile 落用户名/手机号（规范化口径与改资料一致）。
    public long addLocalContact(String name, String username, String phone) {
        long userId = addLocalContact(name, false, 0);
        if (userId != 0) {
            updateUserProfile(userId, null, null, username, phone, null);
        }
        return userId;
    }

    // ------------------------------------------------------------------
    // §4.3 空对话上列表：putMessages 也会自动建对话行，但「先上列表、
    // 暂无消息」（新建联系人/群、选人进聊天页）必须走这里。
    // notify_settings 必须给实例：TL_dialog.serialize 无条件调用，null 即 NPE。
    //
    // phase1 修 R-1（v3 硬伤：新建后列表不显示）：旧版只 putDialogs 写库，
    // 没同步 MessagesController 内存的 dialogs_dict / allDialogs，而对话
    // 列表渲染读的是内存，所以本会话内看不见、重启后才出现。本版补齐
    // 内存同步（putLocalDialogIfNeed，范式照 putDraftDialogIfNeed），
    // 并把 putDialogs 的 check 改为 1（库里已有行则跳过，绝不以
    // top_message=0 的空行 REPLACE 掉已有对话状态）。
    // 幂等：内存已有该对话时只补库行存在性，不动其状态。
    // ------------------------------------------------------------------
    public void ensureDialog(long dialogId) {
        if (dialogId == 0) {
            return;
        }
        MessagesController messagesController = MessagesController.getInstance(currentAccount);
        TLRPC.Dialog existing = messagesController.dialogs_dict.get(dialogId);
        TLRPC.TL_dialog dialog;
        if (existing instanceof TLRPC.TL_dialog) {
            dialog = (TLRPC.TL_dialog) existing;
        } else {
            if (dialogId < 0 && messagesController.getChat(-dialogId) == null) {
                // 本地模式只有普通群（dialogId = -chatId）；查不到 chat 的
                // 负 id（加密对话等）不造行，避免列表出现无主对话。
                return;
            }
            dialog = new TLRPC.TL_dialog();
            dialog.id = dialogId;
            dialog.peer = peerForDialog(dialogId);
            dialog.top_message = 0;
            dialog.read_inbox_max_id = 0;
            dialog.read_outbox_max_id = 0;
            dialog.unread_count = 0;
            // 新建空对话先按「刚刚」排到列表顶部，立即可见可点；
            // 库行 date 由 putDialogsInternal 按消息算（无消息 = 0），
            // 重启后该空对话沉到列表底部但仍在，发首条消息即正常排序。
            dialog.last_message_date = nowSec();
            dialog.notify_settings = new TLRPC.TL_peerNotifySettings();
        }
        // TL_messages_dialogs 已核实存在（TLRPC.java L51941）；其 dialogs / users /
        // chats 字段为 messages_Dialogs 基类的 ArrayList<Dialog/User/Chat> 且已初始化
        // （TLRPC.java L51914 起），直接 add 即可。
        TLRPC.TL_messages_dialogs wrapper = new TLRPC.TL_messages_dialogs();
        wrapper.dialogs.add(dialog);
        if (dialogId > 0) {
            TLRPC.User user = messagesController.getUser(dialogId);
            if (user != null) {
                wrapper.users.add(user);
            }
        } else {
            TLRPC.Chat chat = messagesController.getChat(-dialogId);
            if (chat != null) {
                wrapper.chats.add(chat);
            }
        }
        // putDialogs(messages_Dialogs, int) 已核实（MessagesStorage.java L18303）；
        // check=1 语义为「dialogs 表已有该 did 则跳过」（putDialogsInternal
        // L17666 起核实），保证重复调用不冲掉已有 top_message / 未读数。
        MessagesStorage.getInstance(currentAccount).putDialogs(wrapper, 1);
        if (existing == null) {
            // 内存同步：dialogs_dict + allDialogs + sortDialogs + 通知列表。
            messagesController.putLocalDialogIfNeed(dialog);
        }
    }

    // ------------------------------------------------------------------
    // §4.5 / §5.2 建群：只做普通群（basic group），不用 TL_channel。
    // TL_chat.photo、TL_chatFull.about / participants / notify_settings
    // 必须非 null（serialize 无条件调用，§2.4）。
    // 返回 chatId；调用方（GroupCreateFinalActivity 定稿编辑）随后发
    // NotificationCenter.chatDidCreated，原生「自动进聊天页」流程原样复用。
    // ------------------------------------------------------------------
    public long createLocalGroup(String title, ArrayList<Long> memberIds) {
        long chatId = nextLocalChatId();
        long selfId = selfId();
        int date = nowSec();

        TLRPC.TL_chat chat = new TLRPC.TL_chat();
        chat.id = chatId;
        chat.title = title;
        chat.photo = new TLRPC.TL_chatPhotoEmpty();
        chat.participants_count = memberIds.size() + 1; // 含 self
        chat.date = date;
        chat.version = 1;
        chat.creator = true;
        // R8：left / kicked / deactivated 务必干净，否则 checkCanOpenChat 拦打开。
        chat.left = false;
        chat.kicked = false;
        chat.deactivated = false;
            chat.migrated_to = null;
            chat.default_banned_rights = new TLRPC.TL_chatBannedRights();
            chat.flags |= 1 << 18; // FLAG_18 default_banned_rights

        MessagesController.getInstance(currentAccount).putChat(chat, false);
        ArrayList<TLRPC.Chat> chats = new ArrayList<>();
        chats.add(chat);
        MessagesStorage.getInstance(currentAccount).putUsersAndChats(new ArrayList<>(), chats, true, false);

        TLRPC.TL_chatFull chatFull = new TLRPC.TL_chatFull();
        chatFull.id = chatId;
        chatFull.about = ""; // 非 null：writeString 无空判
        // ChatFull.participants 字段类型为 ChatParticipants 抽象类（TLRPC.java L11255），
        // 必须装 TL_chatParticipants 实例；其 participants 字段为
        // ArrayList<ChatParticipant> 且已初始化（TLRPC.java L37330），直接 add。
        TLRPC.TL_chatParticipants participants = new TLRPC.TL_chatParticipants();
        participants.chat_id = chatId;
        participants.version = 1;
            TLRPC.TL_chatParticipantCreator creator = new TLRPC.TL_chatParticipantCreator();
            creator.user_id = selfId;
            participants.participants.add(creator);
        for (Long memberId : memberIds) {
            if (memberId == selfId) {
                continue;
            }
            participants.participants.add(newParticipant(memberId, selfId, date));
        }
            chatFull.participants = participants;
            chatFull.participants_count = participants.participants.size();
            chatFull.notify_settings = new TLRPC.TL_peerNotifySettings();
            // updateChatInfo(ChatFull, boolean) 已核实（MessagesStorage.java L7766）。
            MessagesStorage.getInstance(currentAccount).updateChatInfo(chatFull, false);
            // fix-phase2bugs：建群当场把 ChatFull 放进内存。旧版只落盘，
            // loadFullChat 内存未命中时会合成空成员并覆盖落盘，群成员被清。
            MessagesController.getInstance(currentAccount).putChatFull(chatFull);

        // phase1 第一验收项：建群当场同步空对话进列表（库 + 内存），
        // 不等占位消息的异步 id 分配回调，返回列表立即可见可点。
        ensureDialog(-chatId);
        // 占位服务消息：保证群立即出现在对话列表（§4.5 建议），
        // 同时 putMessages 会自动建好群对话行（dialogId = -chatId）。
        addLocalChatCreateMessage(chatId, title, memberIds);
        return chatId;
    }

    private TLRPC.TL_chatParticipant newParticipant(long userId, long inviterId, int date) {
        TLRPC.TL_chatParticipant participant = new TLRPC.TL_chatParticipant();
        participant.user_id = userId;
        participant.inviter_id = inviterId;
        participant.date = date;
        return participant;
    }

    // ------------------------------------------------------------------
        // fix-phase2bugs：保证某用户是本地联系人（contacts 表 + 内存标志 + 名单刷新）。
        public void ensureLocalContact(long userId) {
            if (userId == 0 || userId == selfId()) {
                return;
            }
            TLRPC.User user = MessagesController.getInstance(currentAccount).getUser(userId);
            if (user != null) {
                user.contact = true;
                user.mutual_contact = true;
                fixUserFlags(user);
                MessagesController.getInstance(currentAccount).putUser(user, false);
                ArrayList<TLRPC.User> users = new ArrayList<>();
                users.add(user);
                MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, new ArrayList<>(), true, false);
            }
            TLRPC.TL_contact contact = new TLRPC.TL_contact();
            contact.user_id = userId;
            contact.mutual = true;
            ArrayList<TLRPC.TL_contact> contacts = new ArrayList<>();
            contacts.add(contact);
            MessagesStorage.getInstance(currentAccount).putContacts(contacts, false);
            ContactsController.getInstance(currentAccount).loadContacts(true, 0);
        }

        // fix-phase2bugs：本地群加人。原生 addUserToChat 走网络请求，本地总闸
        // 丢弃后成员不落盘、回调不回来，群聊加人后不可用；这里直接改
        // ChatFull.participants + participants_count，落盘并通知各界面。
        public boolean addUserToLocalGroup(long chatId, TLRPC.User user) {
            try {
                if (chatId == 0 || user == null) {
                    return false;
                }
                MessagesController controller = MessagesController.getInstance(currentAccount);
                TLRPC.Chat chat = controller.getChat(chatId);
                if (chat == null) {
                    return false;
                }
                controller.putUser(user, false);
                TLRPC.ChatFull chatFull = controller.getChatFull(chatId);
                if (chatFull == null) {
                    // 内存未命中时先读本地 DB，绝不合成空成员覆盖。
                    chatFull = MessagesStorage.getInstance(currentAccount)
                            .loadChatInfo(chatId, false, new CountDownLatch(1), true, false);
                }
                if (chatFull == null) {
                    TLRPC.TL_chatFull localFull = new TLRPC.TL_chatFull();
                    localFull.id = chatId;
                    localFull.about = "";
                    TLRPC.TL_chatParticipants participants = new TLRPC.TL_chatParticipants();
                    participants.chat_id = chatId;
                    participants.version = 1;
                    TLRPC.TL_chatParticipantCreator creator = new TLRPC.TL_chatParticipantCreator();
                    creator.user_id = selfId();
                    participants.participants.add(creator);
                    localFull.participants = participants;
                    localFull.notify_settings = new TLRPC.TL_peerNotifySettings();
                    chatFull = localFull;
                }
                if (chatFull.participants == null) {
                    TLRPC.TL_chatParticipants participants = new TLRPC.TL_chatParticipants();
                    participants.chat_id = chatId;
                    participants.version = 1;
                    chatFull.participants = participants;
                }
                boolean exists = false;
                for (TLRPC.ChatParticipant participant : chatFull.participants.participants) {
                    if (participant.user_id == user.id) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) {
                    chatFull.participants.participants.add(newParticipant(user.id, selfId(), nowSec()));
                    chatFull.participants.version++;
                }
                chatFull.participants_count = chatFull.participants.participants.size();
                chat.participants_count = chatFull.participants_count;
                controller.putChat(chat, false);
                controller.putChatFull(chatFull);
                ArrayList<TLRPC.Chat> chats = new ArrayList<>();
                chats.add(chat);
                MessagesStorage.getInstance(currentAccount).putUsersAndChats(new ArrayList<>(), chats, true, false);
                MessagesStorage.getInstance(currentAccount).updateChatInfo(chatFull, false);
                ensureDialog(-chatId);
                if (!exists) {
                    TLRPC.TL_messageService message = new TLRPC.TL_messageService();
                    fillMessageHeader(message, -chatId, selfId(), nowSec());
                    TLRPC.TL_messageActionChatAddUser action = new TLRPC.TL_messageActionChatAddUser();
                    action.users.add(user.id);
                    message.action = action;
                    putMessageWithAllocatedId(-chatId, message);
                }
                NotificationCenter.getInstance(currentAccount).postNotificationName(
                        NotificationCenter.chatInfoDidLoad, chatFull, 0, false, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(
                        NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

            // ------------------------------------------------------------------
        // §5.3 消息构造规范：全项目唯一造消息处。
    // id 恒正、对话内单调递增（§4.4 硬规则）；绝不用
    // UserConfig.getNewMessageId() 的负数发号器（R2：负 id 是「发送中」
    // 语义，会被启动时的 checkUnsentMessages 当待发消息处理）。
    // out = (fromUserId == selfId)：以对方身份发的消息自动靠左、带其
    // 头像与名字，与官方渲染一致，零 UI 改动。
    // ------------------------------------------------------------------
    private interface MidCallback {
        void onAllocated(int mid);
    }

    private void allocateMessageId(final long dialogId, final MidCallback callback) {
        synchronized (midLock) {
            Integer last = dialogLastMid.get(dialogId);
            if (last != null) {
                int mid = last + 1;
                dialogLastMid.put(dialogId, mid);
                callback.onAllocated(mid);
                return;
            }
        }
        // 首次为该对话分配：以库内现有 max(mid) 为准（R2）。
        // IntCallback 已核实为单方法函数式接口 void run(int)
        // （MessagesStorage.java L19359），lambda 合法；
        // getDialogMaxMessageId(long, IntCallback) 在 L18317，回调经
        // runOnUIThread 回到 UI 线程执行。
        MessagesStorage.getInstance(currentAccount).getDialogMaxMessageId(dialogId, param -> {
            int mid;
            synchronized (midLock) {
                Integer last = dialogLastMid.get(dialogId);
                mid = Math.max(param, last != null ? last : 0) + 1;
                dialogLastMid.put(dialogId, mid);
            }
            callback.onAllocated(mid);
        });
    }

    private void putMessageWithAllocatedId(final long dialogId, final TLRPC.Message message) {
        putMessageWithAllocatedId(dialogId, message, false);
    }

    // phase3：bannedFail=true 为正常模式封禁模拟发送：先发送中上屏，
    // 6.5 秒后置失败落盘（send_state=2），不推 outbox 双勾。
    private void putMessageWithAllocatedId(final long dialogId, final TLRPC.Message message, final boolean bannedFail) {
        allocateMessageId(dialogId, mid -> {
            message.id = mid;
            // putMessages 七参重载已核实（MessagesStorage.java L13686）：
            // (ArrayList<Message>, withTransaction, useQueue, doNotUpdateDialogDate,
            //  downloadMask, mode, threadMessageId)；实参取官方同类调用范式
            // （MessagesController.java L17075：true, false, false, mask, 0, 0）。
            ArrayList<TLRPC.Message> messages = new ArrayList<>();
            messages.add(message);
            if (bannedFail) {
                message.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING;
                message.unread = true;
            }
            MessagesStorage.getInstance(currentAccount).putMessages(messages, true, false, false, 0, 0, 0);
            if (message.out && !bannedFail) {
                pushOutbox(dialogId, mid);
            }
            // MessageObject 四参构造已由官方调用点核实存在
            // （SendMessagesHelper.java L1895、MessagesController.java L10470）。
            MessageObject messageObject = new MessageObject(currentAccount, message, false, false);
            ArrayList<MessageObject> arrayList = new ArrayList<>();
            arrayList.add(messageObject);
            // 官方共用界面刷新入口（MessagesController.java L22223），不要自己拼通知。
            MessagesController.getInstance(currentAccount).updateInterfaceWithMessages(dialogId, arrayList, 0);
            if (bannedFail) {
                scheduleBannedFail(message);
            }
        });
    }

    // impl3：本地发送即送达/已读：正 id + send_state=0 本就是已发送态，
    // 再把 outbox_max 推到本条，气泡/列表直接双勾，不等服务器已读回执。
    // 发送/转发/重发共用。
    private void pushOutbox(long dialogId, int mid) {
        MessagesController controller = MessagesController.getInstance(currentAccount);
        Integer prevOutbox = controller.dialogs_read_outbox_max.get(dialogId);
        controller.dialogs_read_outbox_max.put(dialogId, Math.max(prevOutbox != null ? prevOutbox : 0, mid));
        TLRPC.Dialog dialog = controller.dialogs_dict.get(dialogId);
        if (dialog != null && dialog.read_outbox_max_id < mid) {
            dialog.read_outbox_max_id = mid;
        }
        LongSparseIntArray outbox = new LongSparseIntArray();
        outbox.put(dialogId, mid);
        MessagesStorage.getInstance(currentAccount).updateDialogsWithReadMessages(null, outbox, null, null, true);
    }

    // round2-d：正常模式发送失败时序定版 6.5 秒（老大口径 6-7 秒取中）。
    // 发送/转发/重发共用此一处，改时序只改这里。
    private static final long BANNED_FAIL_DELAY_MS = 6500;

    // impl3：正常模式封禁模拟，发送中 6.5 秒后置失败落盘。发送/转发/重发共用。
    private void scheduleBannedFail(final TLRPC.Message message) {
        final int failedMid = message.id;
        AndroidUtilities.runOnUIThread(() -> {
            // 期间已被删除/改态则不回写失败态，避免复活已删消息。
            if (message.send_state != MessageObject.MESSAGE_SEND_STATE_SENDING) {
                return;
            }
            message.send_state = MessageObject.MESSAGE_SEND_STATE_SEND_ERROR;
            MessagesStorage.getInstance(currentAccount).markMessageAsSendError(message, 0);
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.messageSendError, failedMid);
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.dialogsNeedReload);
        }, BANNED_FAIL_DELAY_MS);
    }

    private TLRPC.Peer peerForDialog(long dialogId) {
        if (dialogId > 0) {
            TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
            peer.user_id = dialogId;
            return peer;
        } else {
            TLRPC.TL_peerChat peer = new TLRPC.TL_peerChat();
            peer.chat_id = -dialogId;
            return peer;
        }
    }

    private void fillMessageHeader(TLRPC.Message message, long dialogId, long fromUserId, int date) {
        message.peer_id = peerForDialog(dialogId);
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = fromUserId;
        message.from_id = from;
        // MESSAGE_FLAG_HAS_FROM_ID 已核实为 TLRPC 顶层常量（TLRPC.java L70，0x100）。
        message.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        message.out = fromUserId == selfId();
        message.unread = false;
        message.date = date;
    }

    /** §4.2 / §5.3 唯一文本消息入口。date 为消息显示时间（秒），由调用方决定。 */
    public void addLocalMessage(long dialogId, long fromUserId, String text, int date, ArrayList<TLRPC.MessageEntity> entities) {
        TLRPC.TL_message message = new TLRPC.TL_message();
        fillMessageHeader(message, dialogId, fromUserId, date);
        message.message = text != null ? text : "";
        message.entities = entities;
        applyEntities(message, dialogId);
        putMessageWithAllocatedId(dialogId, message);
    }

    // phase3：entities 落盘归一化。input 版 mentionName 转服务器回包版；
    // 文本里的 @username 补 TL_messageEntityMention（服务器原本负责生成）；
    // 非空置 FLAG_7，否则 serialize 丢弃、重启蓝字消失。
    private void applyEntities(TLRPC.Message message, long dialogId) {
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>();
        if (message.entities != null) {
            for (TLRPC.MessageEntity e : message.entities) {
                if (e instanceof TLRPC.TL_inputMessageEntityMentionName) {
                    TLRPC.TL_inputMessageEntityMentionName in = (TLRPC.TL_inputMessageEntityMentionName) e;
                    TLRPC.TL_messageEntityMentionName m = new TLRPC.TL_messageEntityMentionName();
                    m.offset = in.offset;
                    m.length = in.length;
                    m.user_id = in.user_id != null ? in.user_id.user_id : 0;
                    out.add(m);
                } else if (e != null) {
                    out.add(e);
                }
            }
        }
        String text = message.message != null ? message.message : "";
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != '@' || (i > 0 && !Character.isWhitespace(text.charAt(i - 1)))) {
                continue;
            }
            int j = i + 1;
            while (j < text.length() && (Character.isLetterOrDigit(text.charAt(j)) || text.charAt(j) == '_')) {
                j++;
            }
            if (j - i < 2) {
                continue;
            }
            String username = text.substring(i + 1, j);
            if (findUserByUsername(username) == null) {
                continue;
            }
            boolean covered = false;
            for (TLRPC.MessageEntity e : out) {
                if (e.offset == i && e.length >= j - i) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                TLRPC.TL_messageEntityMention mention = new TLRPC.TL_messageEntityMention();
                mention.offset = i;
                mention.length = j - i;
                out.add(mention);
            }
            i = j - 1;
        }
        message.entities = out;
        if (!out.isEmpty()) {
            message.flags |= 0x80; // FLAG_7 has entities
        }
    }

    private TLRPC.User findUserByUsername(String username) {
        try {
            for (TLRPC.User user : MessagesController.getInstance(currentAccount).getUsers().values()) {
                if (user != null && username.equalsIgnoreCase(user.username)) {
                    return user;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // phase3：回复引用落盘（照 SendMessagesHelper 原生范式）。
    private void applyReply(TLRPC.Message message, SendMessagesHelper.SendMessageParams params) {
        if (params == null || params.replyToMsg == null) {
            return;
        }
        TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
        header.flags |= 16; // FLAG_4 reply_to_msg_id
        header.reply_to_msg_id = params.replyToMsg.getId();
        if (params.replyQuote != null && params.replyQuote.text != null
                && params.replyQuote.text.length() > 0) {
            header.quote = true;
            header.flags |= 64 | 1024; // quote_text + quote_offset
            header.quote_text = params.replyQuote.text;
            header.quote_offset = params.replyQuote.offset;
            if (params.replyQuote.entities != null && !params.replyQuote.entities.isEmpty()) {
                header.flags |= 128;
                header.quote_entities = params.replyQuote.entities;
            }
        }
        message.reply_to = header;
        message.flags |= 0x8; // FLAG_3 has reply
    }

    // ==================================================================
    // round2-c：媒体格式发送补齐。旧版 document 分支只补 id 就落盘，
    // 文件仍躺在原路径（相册原图/content 拷贝/临时文件），没进
    // FileLoader 的 document/video/cache 目录；mime 靠 prepare 链猜，
    // tgs/heic/avif/bmp/svg 等常落成 application/octet-stream，气泡按
    // 普通文件渲染甚至空白；filename 属性缺后缀时缓存文件名丢后缀。
    // 这里统一归一化：mime 按扩展名纠正、补 filename/ImageSize/
    // Animated/Video 属性、文件双目录落盘、attachPath 指向落盘副本。
    // ==================================================================
    private static String localMimeForExtension(String ext) {
        if (ext == null) {
            return null;
        }
        switch (ext.toLowerCase(Locale.US)) {
            case "tgs": return "application/x-tgsticker";
            case "webm": return "video/webm";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "png": return "image/png";
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "heic": return "image/heic";
            case "heif": return "image/heif";
            case "avif": return "image/avif";
            case "bmp": return "image/bmp";
            case "svg": return "image/svg+xml";
            case "mp4": return "video/mp4";
            case "mov": return "video/quicktime";
            case "mkv": return "video/x-matroska";
            case "mp3": return "audio/mpeg";
            case "ogg": return "audio/ogg";
            case "opus": return "audio/opus";
            case "m4a": return "audio/m4a";
            case "flac": return "audio/flac";
            case "wav": return "audio/wav";
            default: return null;
        }
    }

    private static String extensionOfPath(String path) {
        if (path == null) {
            return "";
        }
        String name = path;
        int query = name.indexOf('?');
        if (query != -1) {
            name = name.substring(0, query);
        }
        int dot = name.lastIndexOf('.');
        int slash = name.lastIndexOf('/');
        if (dot == -1 || dot < slash || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.US);
    }

    private boolean hasDocumentAttribute(TLRPC.TL_document document, Class<?> type) {
        if (document.attributes != null) {
            for (TLRPC.DocumentAttribute attribute : document.attributes) {
                if (type.isInstance(attribute)) {
                    return true;
                }
            }
        }
        return false;
    }

    // 把 params.path（文件路径或 content:// uri）落到本地文件；失败回 null。
    private File materializeLocalSendFile(String path, String ext) {
        try {
            if (path == null || path.length() == 0) {
                return null;
            }
            if (path.startsWith("content://")) {
                File target = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE),
                        "local_send_" + nextLocalDocumentId()
                                + (ext.length() > 0 ? "." + ext : ""));
                InputStream in = ApplicationLoader.applicationContext
                        .getContentResolver().openInputStream(Uri.parse(path));
                if (in == null) {
                    return null;
                }
                FileOutputStream out = new FileOutputStream(target);
                byte[] buffer = new byte[32768];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                out.close();
                in.close();
                return target.exists() && target.length() > 0 ? target : null;
            }
            File file = new File(path);
            return file.exists() && file.length() > 0 ? file : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * document 发送归一化，返回应写入 message.attachPath 的本地路径
     * （无可用文件时回原 path 或空串，不静默吞消息）。
     */
    private String normalizeLocalDocument(TLRPC.TL_document document, String path) {
        try {
            if (document.attributes == null) {
                document.attributes = new ArrayList<>();
            }
            if (document.id == 0) {
                document.id = nextLocalDocumentId();
                document.access_hash = document.id;
                if (document.dc_id == 0) {
                    document.dc_id = 2;
                }
            }
            if (document.access_hash == 0) {
                document.access_hash = document.id;
            }
            if (document.file_reference == null) {
                document.file_reference = new byte[0];
            }
            if (document.date == 0) {
                document.date = nowSec();
            }
            // 扩展名来源：实际路径 > filename 属性 > mime 反推。
            String ext = extensionOfPath(path);
            TLRPC.TL_documentAttributeFilename filenameAttr = null;
            for (TLRPC.DocumentAttribute attribute : document.attributes) {
                if (attribute instanceof TLRPC.TL_documentAttributeFilename) {
                    filenameAttr = (TLRPC.TL_documentAttributeFilename) attribute;
                    break;
                }
            }
            if (ext.length() == 0 && filenameAttr != null) {
                ext = extensionOfPath(filenameAttr.file_name);
            }
            String mimeForExt = localMimeForExtension(ext);
            if (mimeForExt != null && (document.mime_type == null
                    || document.mime_type.length() == 0
                    || "application/octet-stream".equals(document.mime_type)
                    || !mimeForExt.equals(document.mime_type)
                    && ("application/x-tgsticker".equals(mimeForExt)
                    || "image/gif".equals(mimeForExt)
                    || "video/webm".equals(mimeForExt)))) {
                document.mime_type = mimeForExt;
            }
            if (document.mime_type == null || document.mime_type.length() == 0) {
                document.mime_type = "application/octet-stream";
            }
            if (filenameAttr == null) {
                filenameAttr = new TLRPC.TL_documentAttributeFilename();
                filenameAttr.file_name = "file" + (ext.length() > 0 ? "." + ext : "");
                document.attributes.add(filenameAttr);
            } else if (ext.length() > 0 && extensionOfPath(filenameAttr.file_name).length() == 0) {
                filenameAttr.file_name = (filenameAttr.file_name != null
                        && filenameAttr.file_name.length() > 0
                        ? filenameAttr.file_name : "file") + "." + ext;
            }
            // 源文件：params.path 优先；贴纸/图标发送 path 为空时走注册表。
            File source = materializeLocalSendFile(path, ext);
            if (source == null) {
                TLRPC.Document registryDocument = getLocalIconDocumentById(document.id);
                if (registryDocument != null && registryDocument.localPath != null) {
                    source = new File(registryDocument.localPath);
                    if (!source.exists()) {
                        source = null;
                    }
                }
            }
            if (source != null) {
                document.size = source.length();
                // 图片尺寸属性（gif/webp/png/jpg/heic/avif/bmp 等可解码格式）。
                if (document.mime_type.startsWith("image/")
                        && !hasDocumentAttribute(document,
                        TLRPC.TL_documentAttributeImageSize.class)) {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(source.getAbsolutePath(), bounds);
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        TLRPC.TL_documentAttributeImageSize imageSize =
                                new TLRPC.TL_documentAttributeImageSize();
                        imageSize.w = bounds.outWidth;
                        imageSize.h = bounds.outHeight;
                        document.attributes.add(imageSize);
                    }
                }
                // 视频属性（webm/mp4/mov/mkv 且不是贴纸时补宽高时长）。
                if (document.mime_type.startsWith("video/")
                        && !hasDocumentAttribute(document,
                        TLRPC.TL_documentAttributeVideo.class)
                        && !hasDocumentAttribute(document,
                        TLRPC.TL_documentAttributeSticker.class)
                        && !hasDocumentAttribute(document,
                        TLRPC.TL_documentAttributeCustomEmoji.class)) {
                    TLRPC.TL_documentAttributeVideo video =
                            new TLRPC.TL_documentAttributeVideo();
                    video.supports_streaming = true;
                    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                    try {
                        retriever.setDataSource(source.getAbsolutePath());
                        String width = retriever.extractMetadata(
                                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                        String height = retriever.extractMetadata(
                                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                        String duration = retriever.extractMetadata(
                                MediaMetadataRetriever.METADATA_KEY_DURATION);
                        video.w = width != null ? Integer.parseInt(width) : 0;
                        video.h = height != null ? Integer.parseInt(height) : 0;
                        video.duration = duration != null
                                ? (int) (Long.parseLong(duration) / 1000) : 0;
                    } catch (Exception ignored) {
                    } finally {
                        try {
                            retriever.release();
                        } catch (Exception ignored) {
                        }
                    }
                    document.attributes.add(video);
                }
                // 动画属性：gif/tgs 按动画气泡渲染（webm 贴纸已有 sticker 属性）。
                if (("image/gif".equals(document.mime_type)
                        || "application/x-tgsticker".equals(document.mime_type))
                        && !hasDocumentAttribute(document,
                        TLRPC.TL_documentAttributeAnimated.class)) {
                    document.attributes.add(new TLRPC.TL_documentAttributeAnimated());
                }
                // 双目录落盘：document/video 目录 + cache 目录，文件名与
                // FileLoader.getAttachFileName 同口径（dc_id_id.ext）。
                String fileName = FileLoader.getAttachFileName(document);
                int storeType = document.mime_type.startsWith("video/")
                        ? FileLoader.MEDIA_DIR_VIDEO : FileLoader.MEDIA_DIR_DOCUMENT;
                File stored = new File(FileLoader.getDirectory(storeType), fileName);
                copyFileIfNeeded(source, stored);
                copyFileIfNeeded(source, new File(
                        FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), fileName));
                if (stored.exists() && stored.length() > 0) {
                    document.localPath = stored.getAbsolutePath();
                    return stored.getAbsolutePath();
                }
                document.localPath = source.getAbsolutePath();
                return source.getAbsolutePath();
            }
            return path != null ? path : "";
        } catch (Exception ignored) {
            return path != null ? path : "";
        }
    }

    // phase3：媒体发送本地落盘（图片/相册/文件/语音/贴纸统一入口）。
    // prepare 链已造好 photo/document 与本地缓存文件，这里只组 TL_message。
    public void sendLocalMediaMessage(SendMessagesHelper.SendMessageParams params) {
        if (params == null) {
            return;
        }
        long dialogId = params.peer;
        long fromUserId = getSpeaker(dialogId);
        int date = params.scheduleDate != 0 ? params.scheduleDate : nowSec();
        TLRPC.TL_message message = new TLRPC.TL_message();
        fillMessageHeader(message, dialogId, fromUserId, date);
        message.message = params.caption != null ? params.caption
                : (params.message != null ? params.message : "");
        message.entities = params.entities;
        if (params.photo != null) {
            // round2-c：generatePhotoSizes 造的 photo id/access_hash 为 0，
            // 落盘重读/转发/引用时按 id 找图会串位；补本地 id。
            if (params.photo.id == 0) {
                params.photo.id = nextLocalDocumentId();
                params.photo.access_hash = params.photo.id;
            }
            if (params.photo.file_reference == null) {
                params.photo.file_reference = new byte[0];
            }
            if (params.photo.date == 0) {
                params.photo.date = nowSec();
            }
            TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
            media.flags |= 3;
            media.spoiler = params.hasMediaSpoilers;
            media.photo = params.photo;
            message.media = media;
            if (params.path != null && params.path.length() > 0
                    && new File(params.path).exists()) {
                message.attachPath = params.path;
            } else if (params.photo.sizes != null && !params.photo.sizes.isEmpty()) {
                TLRPC.FileLocation location = params.photo.sizes.get(params.photo.sizes.size() - 1).location;
                if (location != null) {
                    message.attachPath = FileLoader.getInstance(currentAccount)
                            .getPathToAttach(location, true).toString();
                }
            }
            if (message.attachPath == null) {
                message.attachPath = "";
            }
        } else if (params.document != null) {
            TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
            media.flags |= 3;
            media.spoiler = params.hasMediaSpoilers;
            media.document = params.document;
            message.media = media;
            // round2-c：mime/属性/双目录落盘统一归一化（见 normalizeLocalDocument）。
            message.attachPath = normalizeLocalDocument(params.document, params.path);
        } else if (params.location != null) {
            // impl3：实时位置本地降级为静态位置（无广播链，不假装在共享）。
            if (params.location instanceof TLRPC.TL_messageMediaGeoLive) {
                TLRPC.TL_messageMediaGeo geo = new TLRPC.TL_messageMediaGeo();
                geo.geo = params.location.geo != null ? params.location.geo
                        : new TLRPC.TL_geoPointEmpty();
                message.media = geo;
            } else {
                message.media = params.location;
            }
        } else if (params.user != null) {
            // impl3 B-05：联系人卡落盘（分享联系人/附件联系人/转发联系人）。
            TLRPC.TL_messageMediaContact media = new TLRPC.TL_messageMediaContact();
            media.phone_number = params.user.phone != null ? params.user.phone : "";
            media.first_name = params.user.first_name != null ? params.user.first_name : "";
            media.last_name = params.user.last_name != null ? params.user.last_name : "";
            media.vcard = "";
            media.user_id = params.user.id;
            message.media = media;
        } else if (params.poll != null) {
            // impl3 B-05：投票落盘。results 必须非空壳（serialize 直接解引用），
            // 且 flags FLAG_1/FLAG_2 不自动回写，不置则重启后票数清零。
            normalizePollMedia(params.poll);
            message.media = params.poll;
        } else if (params.todo != null) {
            // impl3 B-05：待办落盘。completions 靠 flags FLAG_0 才序列化。
            if (params.todo.completions == null) {
                params.todo.completions = new ArrayList<>();
            }
            params.todo.flags |= 1;
            message.media = params.todo;
        } else if (params.game != null) {
            // impl3 B-05：游戏静态卡落盘（点击走 sendCallback 本地提示）。
            normalizeGame(params.game);
            TLRPC.TL_messageMediaGame media = new TLRPC.TL_messageMediaGame();
            media.game = params.game;
            message.media = media;
        } else if (params.invoice != null) {
            // impl3 B-05：发票静态卡落盘（支付按钮走 sendCallback 本地提示）。
            if (params.invoice.title == null) {
                params.invoice.title = "";
            }
            if (params.invoice.description == null) {
                params.invoice.description = "";
            }
            if (params.invoice.currency == null) {
                params.invoice.currency = "";
            }
            if (params.invoice.start_param == null) {
                params.invoice.start_param = "";
            }
            message.media = params.invoice;
        } else if (params.mediaWebPage != null && params.mediaWebPage.webpage != null) {
            message.media = params.mediaWebPage;
        } else if (params.webPage != null) {
            // impl3：带链接预览的文本，预览卡一并落盘（原文本分支会丢卡）。
            TLRPC.TL_messageMediaWebPage media = new TLRPC.TL_messageMediaWebPage();
            media.webpage = params.webPage;
            message.media = media;
        } else if (params.richMessage != null) {
            // impl3：富文本落盘（原生形态 media 空 + rich_message，flags2 FLAG_13）。
            message.media = new TLRPC.TL_messageMediaEmpty();
            message.rich_message = params.richMessage;
            message.flags2 |= 8192;
        } else {
            // impl3 B-05 兜底：未识别载荷不许静默吞，至少给用户可见提示。
            Toast.makeText(ApplicationLoader.applicationContext,
                    "本地模式不支持发送此类消息", Toast.LENGTH_SHORT).show();
            return;
        }
        message.flags |= 0x200; // FLAG_9 has media
        if (params.params != null && params.params.containsKey("groupId")) {
            try {
                message.grouped_id = Long.parseLong(params.params.get("groupId"));
                if (message.grouped_id != 0) {
                    message.flags |= 131072; // FLAG_17 grouped
                }
            } catch (Exception ignored) {
            }
        }
        applyEntities(message, dialogId);
        applyReply(message, params);
        putMessageWithAllocatedId(dialogId, message, isNormalMode());
    }

    private synchronized long nextLocalDocumentId() {
        SharedPreferences prefs = getPrefs();
        long seq = prefs.getLong("local_next_doc_seq", 1);
        prefs.edit().putLong("local_next_doc_seq", seq + 1).commit();
        return LOCAL_ID_BASE + 900_000_000L + seq;
    }

    // phase3：通话记录落盘（不做真实通话）。私聊 PhoneCall、群 GroupCall。
    public void addLocalCallRecord(long dialogId, boolean video, int durationSec) {
        TLRPC.TL_messageService message = new TLRPC.TL_messageService();
        fillMessageHeader(message, dialogId, getSpeaker(dialogId), nowSec());
        if (dialogId < 0) {
            TLRPC.TL_messageActionGroupCall action = new TLRPC.TL_messageActionGroupCall();
            TLRPC.TL_inputGroupCall call = new TLRPC.TL_inputGroupCall();
            call.id = nextLocalDocumentId();
            call.access_hash = call.id;
            action.call = call;
            action.flags |= 1; // FLAG_0 duration
            action.duration = Math.max(0, durationSec);
            message.action = action;
        } else {
            TLRPC.TL_messageActionPhoneCall action = new TLRPC.TL_messageActionPhoneCall();
            action.call_id = nextLocalDocumentId();
            action.video = video;
            action.flags |= 1 | 2; // reason + duration
            action.reason = new TLRPC.TL_phoneCallDiscardReasonHangup();
            action.duration = Math.max(0, durationSec);
            message.action = action;
        }
        putMessageWithAllocatedId(dialogId, message);
    }

    /** 通话选时长：预设档 + 自定义秒数，确认即落记录。 */
    public void showCallDurationDialog(BaseFragment fragment, long dialogId, boolean video) {
        showCallDurationDialog(fragment != null ? fragment.getParentActivity() : null, dialogId, video);
    }

    // impl3：VoIPHelper 总闸只有 Activity 上下文（无 fragment），补此重载。
    public void showCallDurationDialog(Activity activity, long dialogId, boolean video) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        final int[] presets = dialogId < 0
                ? new int[]{30, 90, 300, 600}
                : new int[]{15, 30, 60, 300, 600};
        String[] labels = new String[presets.length + 1];
        for (int i = 0; i < presets.length; i++) {
            labels[i] = presets[i] < 60 ? presets[i] + " 秒"
                    : (presets[i] / 60) + " 分钟" + (presets[i] % 60 != 0 ? (presets[i] % 60) + " 秒" : "");
        }
        labels[presets.length] = "自定义秒数…";
        String title = dialogId < 0 ? "语音聊天时长" : (video ? "视频通话时长" : "语音通话时长");
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(labels, (d, which) -> {
                    if (which < presets.length) {
                        addLocalCallRecord(dialogId, video, presets[which]);
                    } else {
                        EditText edit = new EditText(activity);
                        edit.setInputType(InputType.TYPE_CLASS_NUMBER);
                        edit.setHint("秒数");
                        new AlertDialog.Builder(activity)
                                .setTitle(title)
                                .setView(edit)
                                .setPositiveButton("确定", (d2, w2) -> {
                                    int sec = 0;
                                    try {
                                        sec = Integer.parseInt(edit.getText().toString().trim());
                                    } catch (Exception ignored) {
                                    }
                                    addLocalCallRecord(dialogId, video, sec);
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // phase3：群在线人数（调试可改）。落 chat_settings_v2 online 列 +
    // 内存 chatInfo，顶栏本地分支优先读 online_count（ChatAvatarContainer）。
    public boolean setChatOnlineCount(long chatId, int count) {
        try {
            int value = Math.max(0, count);
            MessagesStorage.getInstance(currentAccount).updateChatOnlineCount(chatId, value);
            TLRPC.ChatFull info = MessagesController.getInstance(currentAccount).getChatFull(chatId);
            if (info != null) {
                info.online_count = value;
                if (info.participants != null && info.participants_count == 0) {
                    info.participants_count = info.participants.participants.size();
                }
            }
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.chatOnlineCountDidLoad, chatId, value);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public int getChatOnlineCount(long chatId) {
        TLRPC.ChatFull info = MessagesController.getInstance(currentAccount).getChatFull(chatId);
        return info != null ? info.online_count : 0;
    }

    // 建群占位服务消息（§4.5）：与真实 TG 的「群组已创建」提示同形态。
    // TL_messageService（TLRPC.java L61661，具体类 extends Message）与
    // TL_messageActionChatCreate（L25816）类名均已核实；action.users 为
    // MessageAction 基类的 ArrayList<Long> 且已初始化，直接 add。
    private void addLocalChatCreateMessage(long chatId, String title, ArrayList<Long> memberIds) {
        TLRPC.TL_messageService message = new TLRPC.TL_messageService();
        fillMessageHeader(message, -chatId, selfId(), nowSec());
        TLRPC.TL_messageActionChatCreate action = new TLRPC.TL_messageActionChatCreate();
        action.title = title;
        action.users.add(selfId());
        action.users.addAll(memberIds);
        message.action = action;
        putMessageWithAllocatedId(-chatId, message);
    }

    // ------------------------------------------------------------------
    // §5.3 发送总闸：SendMessagesHelper.sendMessage(SendMessageParams) 头部
    // 拦截后转入此处。仅纯文本；带媒体的发送第一期不处理（拦截层直接
    // return，不假装成功，后续期再做本地媒体）。
    // 指定时间白嫖原生定时发送 UI：params.scheduleDate != 0 时用它作
    // message.date 且不进定时队列，立即落盘显示（§5.3 第 4 点）。
    // 字段名按 SendMessageParams 实况核实（SendMessagesHelper.java L12333 起）：
    // message String / peer long / scheduleDate int /
    // entities ArrayList<MessageEntity>；媒体字段：location MessageMedia /
    // photo TL_photo / document TL_document / videoEditedInfo VideoEditedInfo /
    // game TL_game / poll TL_messageMediaPoll / todo / invoice / mediaWebPage。
    // ------------------------------------------------------------------
    public static boolean isPlainTextMessage(SendMessagesHelper.SendMessageParams params) {
        return params != null
                && params.message != null
                && params.location == null
                && params.photo == null
                && params.document == null
                && params.videoEditedInfo == null
                && params.game == null
                && params.poll == null
                && params.todo == null
                && params.invoice == null
                && params.mediaWebPage == null
                && params.path == null;
    }

    public void sendLocalTextMessage(SendMessagesHelper.SendMessageParams params) {
        long dialogId = params.peer;
        long fromUserId = getSpeaker(dialogId);
        int date = params.scheduleDate != 0 ? params.scheduleDate : nowSec();
        TLRPC.TL_message message = new TLRPC.TL_message();
        fillMessageHeader(message, dialogId, fromUserId, date);
        message.message = params.message != null ? params.message : "";
        message.entities = params.entities;
        applyEntities(message, dialogId);
        applyReply(message, params);
        // phase3：正常模式封禁模拟，发送中 6.5 秒后失败；调试照常双勾。
        putMessageWithAllocatedId(dialogId, message, isNormalMode());
    }

    // ------------------------------------------------------------------
    // v3：内置简体中文语言包。assets/zh_hans.xml 为 Telegram 官方翻译平台
    // 导出的完整语言文件（文件头 LanguageCode=zh_hans）。走 LocaleController
    // 的公开入口 applyLanguageFile(File, int)（LocaleController.java L1044）：
    // 它校验文件头三键、把文件拷进 files 目录、注册语言并 applyLanguage
    // 持久化，重启自动保持，故只需成功应用一次（prefs 标记防重复）。
    // ------------------------------------------------------------------
    private static final String KEY_ZH_APPLIED = "zh_applied";

    public void applyChineseLanguage(int account) {
        try {
            if (getPrefs().getBoolean(KEY_ZH_APPLIED, false)) {
                return;
            }
            Context context = ApplicationLoader.applicationContext;
            if (context == null) {
                return;
            }
            File tmpFile = new File(context.getCacheDir(), "zh_hans.xml");
            InputStream in = null;
            FileOutputStream out = null;
            try {
                in = context.getAssets().open("zh_hans.xml");
                out = new FileOutputStream(tmpFile);
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                out.flush();
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Exception ignored) {
                    }
                }
                if (in != null) {
                    try {
                        in.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            // getInstance() 无参版已核实（LocaleController.java L561）。
            if (LocaleController.getInstance().applyLanguageFile(tmpFile, account)) {
                getPrefs().edit().putBoolean(KEY_ZH_APPLIED, true).commit();
            }
        } catch (Exception e) {
            // 语言包应用失败不许影响主流程：保持现状，下次调用再试。
        }
    }

    // ------------------------------------------------------------------
    // v3：「本地助手」改自己的资料：名字 + 是否会员（Premium 星标）。
    // self 即 UserConfig 的 currentUser（getCurrentUser() 已核实，
    // UserConfig.java L256）。改完必须同步三处：内存（putUser）、
    // 库（putUsersAndChats）、账号配置（saveConfig），否则重启回退。
    // flags 存在位经 fixUserFlags 收口（premium 为布尔位，自动回写）。
    // ------------------------------------------------------------------
    public boolean updateSelfProfile(String name, boolean premium) {
        try {
            // round2-a：优先内存表对象（与资料页同源），config 快照
            // 可能旧于库行，拿它落盘会把新字段整份覆盖回旧值。
            TLRPC.User user = MessagesController.getInstance(currentAccount).getUser(selfId());
            if (user == null) {
                user = UserConfig.getInstance(currentAccount).getCurrentUser();
            }
            if (user == null) {
                return false;
            }
            if (name != null && name.trim().length() > 0) {
                user.first_name = name.trim();
            }
            user.premium = premium;
            fixUserFlags(user);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(user);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, new ArrayList<>(), true, false);
            syncSelfUser(user);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ==================================================================
    // phase2：调试模式系统（用户 2026-12-31 亲定）
    // - 设置页「调试模式」开关行默认隐藏，设置页帮助区行连点 3 次切换显隐；
    // - 可见状态与开关状态都存 prefs 持久化，开关默认关；
    // - 开：点头像切换发话人、长按头像改资料、添加私聊/群、改消息
    //   时间/内容、改头像、改个人信息；关：全部入口消失、点头像看资料。
    // 封禁弹窗等正常模式模拟属三期，本期只做到入口消失。
    // ==================================================================
    private static final String KEY_DEBUG_ROW_VISIBLE = "local_debug_row_visible";
    private static final String KEY_DEBUG_ENABLED = "local_debug_enabled";

    public boolean isDebugRowVisible() {
        return getPrefs().getBoolean(KEY_DEBUG_ROW_VISIBLE, false);
    }

    public void setDebugRowVisible(boolean visible) {
        getPrefs().edit().putBoolean(KEY_DEBUG_ROW_VISIBLE, visible).commit();
    }

    // round2-a：帮助区连点计数收口在此（原计数在 SettingsActivity
    // fragment 字段里）。真机失效根因：同名「向我们提问」
    // (R.string.AskAQuestion) 有两处——设置页 id=17 与个人资料页
    // questionRow（资料页帮助区 question/faq/policy 三行），旧版只
    // 在设置页计数，资料页那行点多少次都走原生支持弹窗、永不切换，
    // 调试行遂"常显藏不掉"；且 fragment 重建即清零。计数放
    // LocalMode 实例后两处共用、跨页面重建不清零。3 次（间隔
    // ≤3 秒）切换显隐并持久化，Toast 明示结果免得点了没反馈；
    // 返回 true 表示本次点击完成了切换，宿主据此刷新列表。
    private int debugHelpTapCount;
    private long debugHelpTapTime;

    public boolean onDebugHelpRowTap() {
        long now = System.currentTimeMillis();
        if (now - debugHelpTapTime > 3000) {
            debugHelpTapCount = 0;
        }
        debugHelpTapTime = now;
        debugHelpTapCount++;
        if (debugHelpTapCount < 3) {
            return false;
        }
        debugHelpTapCount = 0;
        boolean visible = !isDebugRowVisible();
        setDebugRowVisible(visible);
        try {
            Toast.makeText(ApplicationLoader.applicationContext,
                    visible ? "调试模式行已显示" : "调试模式行已隐藏",
                    Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
        }
        return true;
    }

    public boolean isDebugEnabled() {
        return getPrefs().getBoolean(KEY_DEBUG_ENABLED, false);
    }

    public static boolean isDebugEnabled(int account) {
        return isLocalMode(account) && getInstance(account).isDebugEnabled();
    }

    public void setDebugEnabled(boolean enabled) {
        SharedPreferences prefs = getPrefs();
        SharedPreferences.Editor editor = prefs.edit().putBoolean(KEY_DEBUG_ENABLED, enabled);
        if (!enabled) {
            // 关调试即恢复正常模式：所有对话的发话人选择清回自己，
            // 否则正常模式下发消息仍会以对方身份发出。
            for (String key : prefs.getAll().keySet()) {
                if (key.startsWith(KEY_SPEAKER_PREFIX)) {
                    editor.remove(key);
                }
            }
        }
        editor.commit();
        // round3：调试开关即时反映到聊天列表标题（关=官方「连接中...」
        // overlay、开=Telegram），借 didUpdateConnectionState 通知
        // LaunchActivity 重算 overlay，不用重启。
        NotificationCenter.getInstance(currentAccount).postNotificationName(
                NotificationCenter.didUpdateConnectionState);
    }

    // ------------------------------------------------------------------
    // phase2：改用户资料（自己/对方共用）。字段传 null 表示不改该项；
    // username/phone 传空串表示清空。落盘三处同步：内存 putUser、库
    // putUsersAndChats、self 时另存账号配置；通知界面刷新名字/头像/电话。
    // ------------------------------------------------------------------
    public boolean updateUserProfile(long userId, String firstName, String lastName,
                                     String username, String phone, Boolean premium) {
        try {
            MessagesController controller = MessagesController.getInstance(currentAccount);
            TLRPC.User user = controller.getUser(userId);
            if (user == null && userId == selfId()) {
                user = UserConfig.getInstance(currentAccount).getCurrentUser();
            }
            if (user == null) {
                return false;
            }
            if (firstName != null && firstName.trim().length() > 0) {
                user.first_name = firstName.trim();
            }
            if (lastName != null) {
                user.last_name = lastName.trim();
            }
            if (username != null) {
                String value = username.trim().replace("@", "");
                user.username = value.length() > 0 ? value : null;
                // final-fix：同步 usernames 列表，避免 getPublicUsername 返回旧值。
                if (user.usernames == null) {
                    user.usernames = new ArrayList<>();
                }
                user.usernames.clear();
                if (user.username != null) {
                    TLRPC.TL_username entry = new TLRPC.TL_username();
                    entry.username = user.username;
                    entry.active = true;
                    entry.editable = true;
                    user.usernames.add(entry);
                }
            }
                if (phone != null) {
                    String value = phone.trim().replace("+", "").replace(" ", "").replace("-", "");
                    user.phone = value.length() > 0 ? value : null;
                }
                // fix-phase2bugs：有名字必显示名字。first 为空但 last 有值时
                // 提升为 first，避免顶栏回退显示手机号。
                if ((user.first_name == null || user.first_name.trim().length() == 0)
                        && user.last_name != null && user.last_name.trim().length() > 0) {
                    user.first_name = user.last_name.trim();
                    user.last_name = "";
                }
                if (userId != selfId()) {
                    user.contact = true;
                    user.mutual_contact = true;
                }
                if (premium != null) {
                user.premium = premium;
            }
            if (user.access_hash == 0) {
                user.access_hash = user.id;
            }
            fixUserFlags(user);
            controller.putUser(user, false);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(user);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, new ArrayList<>(), true, false);
            if (userId == selfId()) {
                // round2-a：saveConfig(false) 不写 prefs "user" 串，
                // 旧版改完重启回退；syncSelfUser 四处同源落盘。
                syncSelfUser(user);
            } else {
                    ensureLocalContact(userId);
                }
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.updateInterfaces,
                    MessagesController.UPDATE_MASK_NAME | MessagesController.UPDATE_MASK_AVATAR
                            | MessagesController.UPDATE_MASK_USER_PHONE);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // round2-b：在线状态可改（更改联系人/我的资料对话框共用，自己同理）。
    // TLRPC 语义（ea76bc3 TLRPC.java UserStatus 基类 L31227 起）：Online 与
    // Offline 共用 expires 字段、无 was_online 字段——Online.expires 是在线
    // 过期时刻，Offline.expires 是上次上线时刻；Recently 只序列化
    // flags/by_me，expires 恒 0。原生渲染 LocaleController.formatUserStatus
    // 只看 expires 与当前时刻：>now 显示 R.string.Online（在线），Recently
    // （expires 0→-100）显示 R.string.Lately（最近曾上线），Offline 显示
    // formatDateOnline 的 R.string.LastSeenFormatted（最近上线于 今天/
    // 昨天/日期 时刻）。原生安卓没有「X 分钟前上线」渲染：LastSeenMinutes/
    // LastSeenHours 只剩注释代码、strings.xml 与 zh_hans.xml 均无此串，
    // 故分钟数按 PC 口径落 was_online=now-N 分钟，文案走安卓官方串。
    // ------------------------------------------------------------------
    public static final int LOCAL_STATUS_ONLINE = 0;
    public static final int LOCAL_STATUS_RECENTLY = 1;
    public static final int LOCAL_STATUS_MINUTES_AGO = 2;
    // 分钟数上限 5 年：防 minutes*60 溢出，超限钳制不报错。
    private static final int LOCAL_STATUS_MAX_MINUTES_AGO = 5 * 365 * 24 * 60;

    public boolean setUserOnlineStatus(long userId, int mode, int minutesAgo) {
        try {
            MessagesController controller = MessagesController.getInstance(currentAccount);
            TLRPC.User user = controller.getUser(userId);
            if (user == null && userId == selfId()) {
                user = UserConfig.getInstance(currentAccount).getCurrentUser();
            }
            if (user == null) {
                return false;
            }
            TLRPC.UserStatus status;
            if (mode == LOCAL_STATUS_ONLINE) {
                TLRPC.TL_userStatusOnline online = new TLRPC.TL_userStatusOnline();
                // 与种号/造联系人一致：MAX_VALUE 永不过期，不随时间翻离线。
                online.expires = Integer.MAX_VALUE;
                status = online;
            } else if (mode == LOCAL_STATUS_RECENTLY) {
                TLRPC.TL_userStatusRecently recently = new TLRPC.TL_userStatusRecently();
                recently.by_me = false;
                // expires 保持 0（线格式不存此字段）；formatUserStatus
                // 首次渲染时自行映射为 -100，存库重读仍为 0，重启稳定。
                status = recently;
            } else if (mode == LOCAL_STATUS_MINUTES_AGO) {
                int minutes = Math.max(1, Math.min(minutesAgo, LOCAL_STATUS_MAX_MINUTES_AGO));
                TLRPC.TL_userStatusOffline offline = new TLRPC.TL_userStatusOffline();
                offline.expires = nowSec() - minutes * 60;
                status = offline;
            } else {
                return false;
            }
            user.status = status;
            if (user.access_hash == 0) {
                user.access_hash = user.id;
            }
            fixUserFlags(user);
            controller.putUser(user, false);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(user);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, new ArrayList<>(), true, false);
            if (userId == selfId()) {
                // round2 合并裁决（B×A）：B 原版手动同步 status 到
                // currentUser 再 saveConfig(false)，但 round2-a 查明
                // saveConfig(false) 不写 prefs "user" 串，状态重启
                // 仍回退。改走 A 的 syncSelfUser 四处同源收口
                // （内存表/currentUser/prefs 真写/库行已在上方写）。
                syncSelfUser(user);
            }
            // UPDATE_MASK_STATUS 是聊天顶栏（ChatActivity updateSubtitle）、
            // 资料页（ProfileActivity updateProfileData）、对话列表
            // （DialogsActivity updateVisibleRows+在线排序）、联系人页
            // 共同监听的掩码；dialogsNeedReload 与改资料既有口径一致。
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_STATUS);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // 对话框单选结果落盘：未选任何一项（原状态不在三类内，如一周内/
    // 一月内/隐藏）返回 true 表示不改；选了分钟数但填的不是正整数
    // 返回 false，调用方提示且其余资料照常保存。
    private boolean applyOnlineStatusSelection(long userId, RadioGroup group, EditText minutesField,
                                               int onlineRadioId, int recentlyRadioId, int minutesRadioId) {
        int checkedId = group.getCheckedRadioButtonId();
        if (checkedId == onlineRadioId) {
            return setUserOnlineStatus(userId, LOCAL_STATUS_ONLINE, 0);
        }
        if (checkedId == recentlyRadioId) {
            return setUserOnlineStatus(userId, LOCAL_STATUS_RECENTLY, 0);
        }
        if (checkedId == minutesRadioId) {
            int minutes;
            try {
                minutes = Integer.parseInt(minutesField.getText().toString().trim());
            } catch (Exception e) {
                return false;
            }
            if (minutes <= 0) {
                return false;
            }
            return setUserOnlineStatus(userId, LOCAL_STATUS_MINUTES_AGO, minutes);
        }
        return true;
    }

    // phase2：改群资料（群名；头像走 setChatAvatarFromUri）。
    public boolean updateChatProfile(long chatId, String title) {
        try {
            MessagesController controller = MessagesController.getInstance(currentAccount);
            TLRPC.Chat chat = controller.getChat(chatId);
            if (chat == null) {
                return false;
            }
            if (title != null && title.trim().length() > 0) {
                chat.title = title.trim();
            }
            controller.putChat(chat, false);
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            chats.add(chat);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(new ArrayList<>(), chats, true, false);
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.updateInterfaces,
                    MessagesController.UPDATE_MASK_CHAT_NAME | MessagesController.UPDATE_MASK_CHAT_AVATAR);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // phase2：头像落盘。TL_userProfilePhoto/TL_chatPhoto 序列化只存
    // photo_id + dc_id，photo_small/big 的 FileLocation 由 readParams 按
    // volume_id=-photo_id、local_id='a'/'c' 重构；ImageLoader 按该
    // location 算缓存文件路径（FileLoader.getPathToAttach），文件存在即
    // 本地加载、不走下载。故把选图缩放后写进 small/big 两个路径，
    // 再把 photo 对象挂到 user/chat 上落盘即可全线渲染。
    // ------------------------------------------------------------------
    // round5：头像选图多格式解码。旧版 BitmapFactory 双开流：
    // HEIC/HEIF、部分 WebP 动图、云相册一次性 Uri 授权都会解码
    // 失败或二次 openInputStream 拿不到流，表现为头像设置不上
    // （联系人/自己/本地助手/群四处同病）。新版：流只读一次进
    // 内存字节，BitmapFactory（jpg/png/webp/gif/bmp）先解，
    // 失败再 ImageDecoder（API 28+，含 HEIC/HEIF/动图首帧），
    // EXIF 方向纠正，透明底压白再写 JPEG。
    private Bitmap decodeAvatarBytes(byte[] bytes) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 800 && bounds.outHeight / (sample * 2) >= 800) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
            if (bitmap != null) {
                return bitmap;
            }
        } catch (Exception ignored) {
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                ImageDecoder.Source source = ImageDecoder.createSource(
                        java.nio.ByteBuffer.wrap(bytes));
                return ImageDecoder.decodeBitmap(source, (decoder, info, src) -> {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    int w = info.getSize().getWidth();
                    int h = info.getSize().getHeight();
                    int maxSide = Math.max(w, h);
                    if (maxSide > 800) {
                        float scale = 800f / maxSide;
                        decoder.setTargetSize(Math.max(1, Math.round(w * scale)),
                                Math.max(1, Math.round(h * scale)));
                    }
                });
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private Bitmap applyExifRotation(byte[] bytes, Bitmap bitmap) {
        try {
            ExifInterface exif = new ExifInterface(new java.io.ByteArrayInputStream(bytes));
            int orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            Matrix matrix = new Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90:
                    matrix.postRotate(90);
                    break;
                case ExifInterface.ORIENTATION_ROTATE_180:
                    matrix.postRotate(180);
                    break;
                case ExifInterface.ORIENTATION_ROTATE_270:
                    matrix.postRotate(270);
                    break;
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                    matrix.postScale(-1, 1);
                    break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                    matrix.postScale(1, -1);
                    break;
                default:
                    return bitmap;
            }
            return Bitmap.createBitmap(bitmap, 0, 0,
                    bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        } catch (Exception ignored) {
            return bitmap;
        }
    }

    private boolean writeAvatarBitmap(Uri uri, File... files) {
        try {
            Context context = ApplicationLoader.applicationContext;
            InputStream in = context.getContentResolver().openInputStream(uri);
            if (in == null) {
                return false;
            }
            byte[] bytes = readAllBytes(in);
            in.close();
            Bitmap bitmap = decodeAvatarBytes(bytes);
            if (bitmap == null) {
                return false;
            }
            bitmap = applyExifRotation(bytes, bitmap);
            int maxSide = Math.max(bitmap.getWidth(), bitmap.getHeight());
            if (maxSide > 800) {
                float scale = 800f / maxSide;
                bitmap = Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, Math.round(bitmap.getWidth() * scale)),
                        Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
            }
            if (bitmap.hasAlpha()) {
                Bitmap flat = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(),
                        Bitmap.Config.ARGB_8888);
                android.graphics.Canvas canvas = new android.graphics.Canvas(flat);
                canvas.drawColor(android.graphics.Color.WHITE);
                canvas.drawBitmap(bitmap, 0, 0, null);
                bitmap = flat;
            }
            for (File file : files) {
                if (file == null) {
                    continue;
                }
                File parent = file.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                FileOutputStream out = new FileOutputStream(file);
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
                out.flush();
                out.close();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private TLRPC.TL_fileLocationToBeDeprecated avatarLocation(long photoId, int localId) {
        TLRPC.TL_fileLocationToBeDeprecated location = new TLRPC.TL_fileLocationToBeDeprecated();
        location.volume_id = -photoId;
        location.local_id = localId;
        location.dc_id = 2;
        return location;
    }

    public boolean setUserAvatarFromUri(long userId, Uri uri) {
        try {
            MessagesController controller = MessagesController.getInstance(currentAccount);
            TLRPC.User user = controller.getUser(userId);
            if (user == null && userId == selfId()) {
                user = UserConfig.getInstance(currentAccount).getCurrentUser();
            }
            if (user == null || uri == null) {
                return false;
            }
            long photoId = System.currentTimeMillis();
            TLRPC.TL_userProfilePhoto photo = new TLRPC.TL_userProfilePhoto();
            photo.photo_id = photoId;
            photo.dc_id = 2;
            photo.photo_small = avatarLocation(photoId, 'a');
            photo.photo_big = avatarLocation(photoId, 'c');
            FileLoader fileLoader = FileLoader.getInstance(currentAccount);
                // fix-phase2bugs：small 渲染读 cache 目录、big 读 image 目录，
                // 两处都写，避免头像改了列表/顶栏仍不显示。
                if (!writeAvatarBitmap(uri,
                        fileLoader.getPathToAttach(photo.photo_small, true),
                        fileLoader.getPathToAttach(photo.photo_small),
                        fileLoader.getPathToAttach(photo.photo_big, true),
                        fileLoader.getPathToAttach(photo.photo_big))) {
                return false;
            }
            user.photo = photo;
            if (user.access_hash == 0) {
                user.access_hash = user.id;
            }
            fixUserFlags(user);
            controller.putUser(user, false);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(user);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, new ArrayList<>(), true, false);
            if (userId == selfId()) {
                syncSelfUser(user);
            }
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_AVATAR);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
            postDelayedInterfaceRefresh(MessagesController.UPDATE_MASK_AVATAR
                    | MessagesController.UPDATE_MASK_NAME, null);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean setChatAvatarFromUri(long chatId, Uri uri) {
        try {
            MessagesController controller = MessagesController.getInstance(currentAccount);
            TLRPC.Chat chat = controller.getChat(chatId);
            if (chat == null || uri == null) {
                return false;
            }
            long photoId = System.currentTimeMillis();
            TLRPC.TL_chatPhoto photo = new TLRPC.TL_chatPhoto();
            photo.photo_id = photoId;
            photo.dc_id = 2;
            photo.photo_small = avatarLocation(photoId, 'a');
            photo.photo_big = avatarLocation(photoId, 'c');
            FileLoader fileLoader = FileLoader.getInstance(currentAccount);
                if (!writeAvatarBitmap(uri,
                        fileLoader.getPathToAttach(photo.photo_small, true),
                        fileLoader.getPathToAttach(photo.photo_small),
                        fileLoader.getPathToAttach(photo.photo_big, true),
                        fileLoader.getPathToAttach(photo.photo_big))) {
                return false;
            }
            chat.photo = photo;
            controller.putChat(chat, false);
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            chats.add(chat);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(new ArrayList<>(), chats, true, false);
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT_AVATAR);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
            postDelayedInterfaceRefresh(MessagesController.UPDATE_MASK_CHAT_AVATAR
                    | MessagesController.UPDATE_MASK_CHAT_NAME, null);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // phase2：改已发消息文字。putMessages 是 REPLACE 写（同 uid+mid 覆盖），
    // 界面走官方 replaceMessagesObjects 通知原地替换；若该条是对话最后
    // 一条，同步刷新列表预览。不置 edit_date，避免出现「已编辑」标记。
    // ------------------------------------------------------------------
    public boolean editLocalMessageText(long dialogId, int mid, String newText) {
        try {
            MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
            TLRPC.Message message = storage.getMessage(dialogId, mid);
            if (message == null || newText == null) {
                return false;
            }
            message.message = newText;
            message.entities = null;
            ArrayList<TLRPC.Message> messages = new ArrayList<>();
            messages.add(message);
            storage.putMessages(messages, true, false, false, 0, 0, 0);
            ArrayList<MessageObject> objects = new ArrayList<>();
            objects.add(new MessageObject(currentAccount, message, false, false));
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.replaceMessagesObjects, dialogId, objects);
            refreshDialogPreview(dialogId);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // phase2：改已发消息时间并按时间重排（照 PC 版 fix13 语义）。
    // 安卓历史顺序由 mid 决定，故做 mid 轮转：取该对话全部消息与现有
    // mid 集合，目标消息改 date 后全量按 (date, 旧 mid) 排序，把排序后
    // 的消息依次赋回升序 mid 集合——消息内容（含 from_id/媒体）随行，
    // 位置与日期分组随之正确。reply_to 指针按旧->新 mid 映射同步修正。
    // 落盘 putMessages REPLACE 全量重写（升序写入，最后一条 max mid
    // 触发 dialogs 表 date/top 更新）；界面 replaceMessagesObjects 全量
    // 替换；列表预览与排序同步刷新。重启后顺序以库为准，不回退。
    // ------------------------------------------------------------------
    public boolean retimeLocalMessage(long dialogId, int mid, int newDateSec) {
        try {
            MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
            ArrayList<TLRPC.Message> all = storage.getAllDialogMessages(dialogId);
            TLRPC.Message target = null;
            ArrayList<Integer> mids = new ArrayList<>();
            for (TLRPC.Message message : all) {
                mids.add(message.id);
                if (message.id == mid) {
                    target = message;
                }
            }
            if (target == null || all.isEmpty()) {
                return false;
            }
            target.date = newDateSec;
            Collections.sort(mids);
            ArrayList<TLRPC.Message> sorted = new ArrayList<>(all);
            Collections.sort(sorted, (a, b) -> a.date != b.date
                    ? Integer.compare(a.date, b.date)
                    : Integer.compare(a.id, b.id));
            HashMap<Integer, Integer> idRemap = new HashMap<>();
            for (int i = 0; i < sorted.size(); i++) {
                idRemap.put(sorted.get(i).id, mids.get(i));
            }
            for (int i = 0; i < sorted.size(); i++) {
                TLRPC.Message message = sorted.get(i);
                message.id = mids.get(i);
                if (message.reply_to != null && message.reply_to.reply_to_msg_id != 0) {
                    Integer remapped = idRemap.get(message.reply_to.reply_to_msg_id);
                    if (remapped != null) {
                        message.reply_to.reply_to_msg_id = remapped;
                    }
                }
            }
            // sorted 此时即 mid 升序；升序写入保证最后一条推进 dialogs 行。
            storage.putMessages(sorted, true, false, false, 0, 0, 0);
            dialogLastMid.put(dialogId, mids.get(mids.size() - 1));
            ArrayList<MessageObject> objects = new ArrayList<>();
            for (TLRPC.Message message : sorted) {
                objects.add(new MessageObject(currentAccount, message, false, false));
            }
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.replaceMessagesObjects, dialogId, objects);
            refreshDialogPreview(dialogId);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // phase2：对话列表预览跟随（最后一条消息与时间、列表排序）。
    // 以库内 max mid 的消息为准重算内存 dialog 与 dialogMessage 缓存。
    public void refreshDialogPreview(long dialogId) {
        try {
            MessagesController controller = MessagesController.getInstance(currentAccount);
            TLRPC.Dialog dialog = controller.dialogs_dict.get(dialogId);
            if (dialog == null) {
                return;
            }
            ArrayList<TLRPC.Message> all = MessagesStorage.getInstance(currentAccount).getAllDialogMessages(dialogId);
            if (!all.isEmpty()) {
                TLRPC.Message top = all.get(all.size() - 1);
                dialog.top_message = top.id;
                dialog.last_message_date = top.date;
                ArrayList<MessageObject> preview = new ArrayList<>();
                preview.add(new MessageObject(currentAccount, top, false, false));
                controller.dialogMessage.put(dialogId, preview);
            }
            controller.sortDialogs(null);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
        } catch (Exception e) {
            // 预览刷新失败不影响已落盘的数据，重启后从库重载即正确。
        }
    }

    // ------------------------------------------------------------------
    // phase2：头像选图（系统相册）。pending 状态静态保存，宿主 fragment
    // 在 onActivityResultFragment 里转交 handleAvatarActivityResult。
    // type: 0=给用户换头像 1=给群换头像 2=只回传 Uri（新建联系人/群时
    // 对象尚不存在，先存 Uri 建完再应用）。
    // ------------------------------------------------------------------
    public static final int REQUEST_LOCAL_AVATAR = 9907;

    public interface UriCallback {
        void accept(Uri uri);
    }
    private static int pendingAvatarType = -1;
    private static long pendingAvatarId;
    private static UriCallback pendingAvatarUriCallback;
    private static Runnable pendingAvatarDone;

    public void startAvatarPick(BaseFragment fragment, int type, long targetId,
                                UriCallback uriCallback, Runnable onDone) {
        if (fragment == null) {
            return;
        }
        pendingAvatarType = type;
        pendingAvatarId = targetId;
        pendingAvatarUriCallback = uriCallback;
        pendingAvatarDone = onDone;
        Intent intent = new Intent(Intent.ACTION_PICK);
        intent.setType("image/*");
        // round5：部分相册对 image/* 过滤掉 HEIC/HEIF/WebP，
        // 显式列全格式让它们能被选到，解码侧已全接。
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "image/jpeg", "image/png", "image/webp", "image/gif",
                "image/heic", "image/heif", "image/bmp", "image/x-ms-bmp"});
        fragment.startActivityForResult(intent, REQUEST_LOCAL_AVATAR);
    }

    public boolean handleAvatarActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_LOCAL_AVATAR) {
            return false;
        }
        int type = pendingAvatarType;
        long targetId = pendingAvatarId;
        UriCallback uriCallback = pendingAvatarUriCallback;
        Runnable onDone = pendingAvatarDone;
        pendingAvatarType = -1;
        pendingAvatarUriCallback = null;
        pendingAvatarDone = null;
        if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            boolean ok = true;
            if (type == 0) {
                ok = setUserAvatarFromUri(targetId, uri);
            } else if (type == 1) {
                ok = setChatAvatarFromUri(targetId, uri);
            } else if (type == 2 && uriCallback != null) {
                uriCallback.accept(uri);
            }
            Context context = ApplicationLoader.applicationContext;
            if (context != null && type != 2) {
                Toast.makeText(context, ok ? "头像已更新"
                        : "头像更新失败：图片读不出或格式不支持，换一张 JPG/PNG 试试",
                        Toast.LENGTH_LONG).show();
            }
        }
        if (onDone != null) {
            onDone.run();
        }
        return true;
    }

    // ------------------------------------------------------------------
    // phase2：编辑对话框（调试模式）。全部收口在此，宿主 fragment 只传
    // 目标 id；保存即落盘并通知界面刷新。表单为原生 AlertDialog 形态，
    // 与既有本地助手/新建联系人表单一致。
    // ------------------------------------------------------------------
    private EditText addEditField(Context context, LinearLayout layout, String hint, String value, int inputType) {
        EditText edit = new EditText(context);
        edit.setHint(hint);
        if (value != null) {
            edit.setText(value);
        }
        if (inputType != 0) {
            edit.setInputType(inputType);
        }
        layout.addView(edit);
        return edit;
    }

    // ------------------------------------------------------------------
    // round5：手机号区号两段输入（新建/改联系人/改自己三处共用）。
    // 存库仍是纯数字全号（区号+号码，如 8613800000000），原生
    // PhoneFormat 按区号自动排版显示（+66 46-564-646 式）；
    // 表单拆「区号（+86/+1）+ 号码」两格，老数据无区号时整串
    // 落号码格、区号留空，不崩不丢。
    // ------------------------------------------------------------------
    private static final String[] KNOWN_CALLING_CODES = {
            "852", "853", "855", "856", "880", "886", "971", "972", "974", "998",
            "380", "375", "420", "421", "353", "358", "372", "371", "370",
            "86", "81", "82", "84", "91", "92", "93", "94", "95", "98",
            "60", "61", "62", "63", "64", "65", "66", "90", "44", "49", "33",
            "34", "39", "41", "43", "45", "46", "47", "48", "55", "52", "54",
            "56", "57", "51", "27", "20", "234", "254", "7", "1"};

    public static String[] splitPhone(String phone) {
        String digits = phone == null ? "" : phone.replaceAll("[^0-9]", "");
        if (digits.length() == 0) {
            return new String[]{"", ""};
        }
        for (String code : KNOWN_CALLING_CODES) {
            if (digits.startsWith(code) && digits.length() > code.length() + 4) {
                return new String[]{"+" + code, digits.substring(code.length())};
            }
        }
        return new String[]{"", digits};
    }

    public static String combinePhone(String code, String number) {
        String numberDigits = number == null ? "" : number.replaceAll("[^0-9]", "");
        if (numberDigits.length() == 0) {
            return "";
        }
        String codeDigits = code == null ? "" : code.replaceAll("[^0-9]", "");
        return codeDigits + numberDigits;
    }

    private EditText[] addPhoneFields(Activity activity, LinearLayout layout, String existingPhone) {
        String[] parts = splitPhone(existingPhone);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        EditText codeEdit = new EditText(activity);
        codeEdit.setHint("区号 +86");
        codeEdit.setText(parts[0]);
        codeEdit.setInputType(InputType.TYPE_CLASS_PHONE);
        float density = activity.getResources().getDisplayMetrics().density;
        row.addView(codeEdit, new LinearLayout.LayoutParams(
                (int) (96 * density), LinearLayout.LayoutParams.WRAP_CONTENT));
        EditText numberEdit = new EditText(activity);
        numberEdit.setHint("手机号（可空）");
        numberEdit.setText(parts[1]);
        numberEdit.setInputType(InputType.TYPE_CLASS_PHONE);
        row.addView(numberEdit, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        layout.addView(row);
        return new EditText[]{codeEdit, numberEdit};
    }

    private String readPhone(EditText[] phoneFields) {
        return combinePhone(phoneFields[0].getText().toString(),
                phoneFields[1].getText().toString());
    }

    // round5：在线状态单选控件（改资料/新建联系人共用）。
    // user 非空按其 status 预填；user 为空（新建）默认在线。
    private static class StatusSelection {
        RadioGroup group;
        EditText minutes;
        int onlineId;
        int recentlyId;
        int minutesId;
    }

    private StatusSelection addStatusSelection(Activity activity, LinearLayout layout,
                                               TLRPC.User user) {
        StatusSelection selection = new StatusSelection();
        TextView statusLabel = new TextView(activity);
        statusLabel.setText("在线状态");
        layout.addView(statusLabel);
        RadioGroup statusGroup = new RadioGroup(activity);
        statusGroup.setOrientation(LinearLayout.VERTICAL);
        RadioButton onlineRadio = new RadioButton(activity);
        onlineRadio.setId(View.generateViewId());
        onlineRadio.setText(LocaleController.getString("Online", R.string.Online));
        statusGroup.addView(onlineRadio);
        RadioButton recentlyRadio = new RadioButton(activity);
        recentlyRadio.setId(View.generateViewId());
        recentlyRadio.setText(LocaleController.getString("Lately", R.string.Lately));
        statusGroup.addView(recentlyRadio);
        RadioButton minutesRadio = new RadioButton(activity);
        minutesRadio.setId(View.generateViewId());
        minutesRadio.setText("离线（多少分钟前上线）");
        statusGroup.addView(minutesRadio);
        layout.addView(statusGroup);
        selection.group = statusGroup;
        selection.onlineId = onlineRadio.getId();
        selection.recentlyId = recentlyRadio.getId();
        selection.minutesId = minutesRadio.getId();
        int statusNow = nowSec();
        String minutesPrefill = "";
        if (user == null) {
            statusGroup.check(selection.onlineId);
        } else if (user.status != null && user.status.expires > statusNow) {
            statusGroup.check(selection.onlineId);
        } else if (user.status instanceof TLRPC.TL_userStatusRecently
                || (user.status != null && (user.status.expires == -100 || user.status.expires == -1000))) {
            statusGroup.check(selection.recentlyId);
        } else if (user.status != null && user.status.expires > 0) {
            statusGroup.check(selection.minutesId);
            minutesPrefill = String.valueOf(Math.max(1, (statusNow - user.status.expires + 30) / 60));
        }
        selection.minutes = addEditField(activity, layout,
                "分钟数，如 5=5 分钟前、120=2 小时前",
                minutesPrefill, InputType.TYPE_CLASS_NUMBER);
        selection.minutes.setEnabled(statusGroup.getCheckedRadioButtonId() == selection.minutesId);
        statusGroup.setOnCheckedChangeListener((group, checkedId) ->
                selection.minutes.setEnabled(checkedId == selection.minutesId));
        return selection;
    }

    private boolean applyStatusSelection(long userId, StatusSelection selection) {
        return applyOnlineStatusSelection(userId, selection.group, selection.minutes,
                selection.onlineId, selection.recentlyId, selection.minutesId);
    }

        /**
         * fix-phase2bugs：共用本地新建联系人表单。原生 NewContactBottomSheet
         * 保存走网络 importContacts，本地总闸丢弃后名字/联系人都不落盘；
         * 联系人页 FAB、搜索手机号新建、列表页新建统一走这里。
         */
        public void showAddContactDialog(BaseFragment fragment, String presetPhone, Runnable onDone) {
            if (fragment == null || fragment.getParentActivity() == null) {
                return;
            }
            Activity activity = fragment.getParentActivity();
            LinearLayout layout = new LinearLayout(activity);
            layout.setOrientation(LinearLayout.VERTICAL);
            int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
            layout.setPadding(pad, pad / 2, pad, 0);
            EditText nameEdit = addEditField(activity, layout, "名字", "", 0);
            EditText usernameEdit = addEditField(activity, layout, "用户名（飞机号，可空）", "", 0);
            EditText[] phoneFields = addPhoneFields(activity, layout, presetPhone);
            CheckBox premiumCheck = new CheckBox(activity);
            premiumCheck.setText("会员（Premium 星标）");
            layout.addView(premiumCheck);
            // round5：新建当场设在线状态与会员图标，不用建完再改。
            StatusSelection statusSelection = addStatusSelection(activity, layout, null);
            Button avatarButton = new Button(activity);
            avatarButton.setText("选择头像（可空）");
            layout.addView(avatarButton);
            Button iconButton = new Button(activity);
            iconButton.setText("会员图标（可空）");
            layout.addView(iconButton);
            ScrollView scrollView = new ScrollView(activity);
            scrollView.addView(layout);
            final Uri[] avatarUri = new Uri[1];
            final long[] iconDocId = new long[1];
            AlertDialog dialog = new AlertDialog.Builder(activity)
                    .setTitle("新建联系人")
                    .setView(scrollView)
                    .setPositiveButton("添加", (d, which) -> {
                        String name = nameEdit.getText().toString().trim();
                        if (name.length() == 0) {
                            Toast.makeText(activity, "名字不能为空", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        long userId = addLocalContact(name,
                                premiumCheck.isChecked() || iconDocId[0] != 0, iconDocId[0]);
                        if (userId == 0) {
                            Toast.makeText(activity, "新建联系人失败", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        updateUserProfile(userId, name, null,
                                usernameEdit.getText().toString(), readPhone(phoneFields), null);
                        boolean statusOk = applyStatusSelection(userId, statusSelection);
                        if (avatarUri[0] != null) {
                            setUserAvatarFromUri(userId, avatarUri[0]);
                        }
                        if (iconDocId[0] != 0) {
                            // 走一遍设图标通知链，列表立刻显示新图标。
                            setUserEmojiStatus(userId, iconDocId[0]);
                        }
                        Toast.makeText(activity, statusOk ? "已添加联系人：" + name
                                : "已添加联系人：" + name + "，分钟数无效，在线状态未更改",
                                Toast.LENGTH_SHORT).show();
                        if (onDone != null) {
                            onDone.run();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .create();
            avatarButton.setOnClickListener(v -> {
                dialog.hide();
                startAvatarPick(fragment, 2, 0, uri -> {
                    avatarUri[0] = uri;
                    avatarButton.setText("头像已选（点此重选）");
                }, () -> {
                    if (!dialog.isShowing()) {
                        dialog.show();
                    }
                });
            });
            iconButton.setOnClickListener(v -> {
                dialog.hide();
                showEmojiStatusPickerForResult(fragment, iconDocId[0], docId -> {
                    iconDocId[0] = docId;
                    if (docId != 0) {
                        premiumCheck.setChecked(true);
                        iconButton.setText("会员图标已选（点此重选）");
                    } else {
                        iconButton.setText("会员图标（可空）");
                    }
                    if (!dialog.isShowing()) {
                        dialog.show();
                    }
                });
            });
            dialog.show();
        }

        /** 改用户资料（自己/对方）：昵称、用户名、手机号、会员、在线状态、头像。 */
    public void showEditUserDialog(BaseFragment fragment, long userId, Runnable onDone) {
        Activity activity = fragment != null ? fragment.getParentActivity() : null;
        // phase3：正常模式改自己资料弹封禁框（本地编辑表单统一收口）。
        if (userId == selfId() && isNormalMode()) {
            showBannedDialog(activity);
            return;
        }
        if (activity == null) {
            return;
        }
        TLRPC.User user = MessagesController.getInstance(currentAccount).getUser(userId);
        if (user == null && userId == selfId()) {
            user = UserConfig.getInstance(currentAccount).getCurrentUser();
        }
            if (user == null) {
                Toast.makeText(fragment.getParentActivity(), "联系人资料未加载，请返回重试", Toast.LENGTH_SHORT).show();
                return;
            }
            LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad / 2, pad, 0);
        EditText firstNameEdit = addEditField(activity, layout, "昵称", user.first_name, 0);
        EditText lastNameEdit = addEditField(activity, layout, "姓氏（可空）", user.last_name, 0);
        EditText usernameEdit = addEditField(activity, layout, "用户名（可空）", user.username, 0);
        EditText[] phoneFields = addPhoneFields(activity, layout, user.phone);
        CheckBox premiumCheck = new CheckBox(activity);
        premiumCheck.setText("会员（Premium 星标）");
        premiumCheck.setChecked(user.premium);
        layout.addView(premiumCheck);
        // round2-b/round5：在线状态单选（共用控件，预填当前状态）。
        StatusSelection statusSelection = addStatusSelection(activity, layout, user);
        Button avatarButton = new Button(activity);
        avatarButton.setText("更换头像");
        layout.addView(avatarButton);
        Button iconButton = new Button(activity);
        iconButton.setText("状态图标");
        layout.addView(iconButton);
        Button importIconButton = new Button(activity);
        importIconButton.setText("导入图标包");
        layout.addView(importIconButton);
        ScrollView scrollView = new ScrollView(activity);
        scrollView.addView(layout);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(userId == selfId() ? "更改我的资料" : "更改联系人资料")
                .setView(scrollView)
                .setPositiveButton("保存", (d, which) -> {
                    boolean ok = updateUserProfile(userId,
                            firstNameEdit.getText().toString(),
                            lastNameEdit.getText().toString(),
                            usernameEdit.getText().toString(),
                            readPhone(phoneFields),
                            premiumCheck.isChecked());
                    boolean statusOk = applyStatusSelection(userId, statusSelection);
                    Toast.makeText(activity, !ok ? "保存失败"
                            : (statusOk ? "资料已更新" : "资料已更新，分钟数无效，在线状态未更改"),
                            Toast.LENGTH_SHORT).show();
                    if (onDone != null) {
                        onDone.run();
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        avatarButton.setOnClickListener(v -> {
            // 先保存当前表单再选图，避免选图回来表单丢失。
            updateUserProfile(userId,
                    firstNameEdit.getText().toString(),
                    lastNameEdit.getText().toString(),
                    usernameEdit.getText().toString(),
                    readPhone(phoneFields),
                    premiumCheck.isChecked());
            applyStatusSelection(userId, statusSelection);
            dialog.dismiss();
            startAvatarPick(fragment, 0, userId, null, onDone);
        });
        iconButton.setOnClickListener(v -> {
            updateUserProfile(userId,
                    firstNameEdit.getText().toString(),
                    lastNameEdit.getText().toString(),
                    usernameEdit.getText().toString(),
                    readPhone(phoneFields),
                    premiumCheck.isChecked());
            applyStatusSelection(userId, statusSelection);
            dialog.dismiss();
            showEmojiStatusPicker(fragment, userId, onDone);
        });
        importIconButton.setOnClickListener(v -> {
            dialog.dismiss();
            showIconImportMenu(fragment, userId, onDone);
        });
        dialog.show();
    }

    /** 改群资料：群名、头像、在线人数。 */
    public void showEditChatDialog(BaseFragment fragment, long chatId, Runnable onDone) {
        Activity activity = fragment != null ? fragment.getParentActivity() : null;
        if (activity == null) {
            return;
        }
        TLRPC.Chat chat = MessagesController.getInstance(currentAccount).getChat(chatId);
        if (chat == null) {
            return;
        }
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad / 2, pad, 0);
        EditText titleEdit = addEditField(activity, layout, "群名称", chat.title, 0);
        int currentOnline = getChatOnlineCount(chatId);
        EditText onlineEdit = addEditField(activity, layout, "在线人数（0=按成员实际在线）",
                currentOnline > 0 ? String.valueOf(currentOnline) : "",
                InputType.TYPE_CLASS_NUMBER);
        Button avatarButton = new Button(activity);
        avatarButton.setText("更换群头像");
        layout.addView(avatarButton);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("更改群资料")
                .setView(layout)
                .setPositiveButton("保存", (d, which) -> {
                    boolean ok = updateChatProfile(chatId, titleEdit.getText().toString());
                    try {
                        String value = onlineEdit.getText().toString().trim();
                        setChatOnlineCount(chatId, value.length() > 0 ? Integer.parseInt(value) : 0);
                    } catch (Exception ignored) {
                    }
                    Toast.makeText(activity, ok ? "群资料已更新" : "保存失败", Toast.LENGTH_SHORT).show();
                    if (onDone != null) {
                        onDone.run();
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        avatarButton.setOnClickListener(v -> {
            updateChatProfile(chatId, titleEdit.getText().toString());
            dialog.dismiss();
            startAvatarPick(fragment, 1, chatId, null, onDone);
        });
        dialog.show();
    }

    /** 改已发消息文字（长按消息菜单入口）。 */
    public void showEditMessageTextDialog(BaseFragment fragment, long dialogId, int mid, String currentText, Runnable onDone) {
        Activity activity = fragment != null ? fragment.getParentActivity() : null;
        if (activity == null) {
            return;
        }
        EditText edit = new EditText(activity);
        edit.setText(currentText != null ? currentText : "");
        edit.setSelection(edit.getText().length());
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        edit.setPadding(pad, pad / 2, pad, pad / 2);
        new AlertDialog.Builder(activity)
                .setTitle("修改聊天内容")
                .setView(edit)
                .setPositiveButton("保存", (d, which) -> {
                    boolean ok = editLocalMessageText(dialogId, mid, edit.getText().toString());
                    Toast.makeText(activity, ok ? "内容已更新" : "保存失败", Toast.LENGTH_SHORT).show();
                    if (onDone != null) {
                        onDone.run();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 改已发消息详细时间（日期+时间两段选择，预填当前时刻），改完重排。 */
    public void showRetimeDialog(BaseFragment fragment, long dialogId, int mid, int currentDateSec, Runnable onDone) {
        Activity activity = fragment != null ? fragment.getParentActivity() : null;
        if (activity == null) {
            return;
        }
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(currentDateSec * 1000L);
        new DatePickerDialog(activity, (dateView, year, month, dayOfMonth) -> {
            new TimePickerDialog(activity, (timeView, hourOfDay, minute) -> {
                Calendar result = Calendar.getInstance();
                result.set(year, month, dayOfMonth, hourOfDay, minute, 0);
                result.set(Calendar.MILLISECOND, 0);
                int newDateSec = (int) (result.getTimeInMillis() / 1000L);
                boolean ok = retimeLocalMessage(dialogId, mid, newDateSec);
                Toast.makeText(activity, ok ? "时间已更新" : "保存失败", Toast.LENGTH_SHORT).show();
                if (onDone != null) {
                    onDone.run();
                }
            }, calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), true).show();
        }, calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH), calendar.get(Calendar.DAY_OF_MONTH)).show();
    }

    // ==================================================================
    // phase3 A：正常模式封禁模拟（调试关＝正常模式）
    // ==================================================================
    public boolean isNormalMode() {
        return isLocalMode(currentAccount) && !isDebugEnabled();
    }

    public static boolean isNormalMode(int account) {
        return isLocalMode(account) && !isDebugEnabled(account);
    }

    public void showBannedDialog(BaseFragment fragment) {
        Activity activity = fragment != null ? fragment.getParentActivity() : null;
        showBannedDialog(activity);
    }

    public void showBannedDialog(Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        new AlertDialog.Builder(activity)
                .setMessage("该账户由于违反规定，已被永久封禁。")
                .setPositiveButton("确定", null)
                .show();
    }

    // ==================================================================
    // phase3 B4：状态图标（导入/菜单化点选/设置渲染）
    // 注册表 filesDir/localmode-icons/registry.json；源文件同目录永久存，
    // 缓存文件预置 FileLoader.getPathToAttach(document)；document 喂
    // AnimatedEmojiDrawable fetcher，三处渲染走原生 emoji_status。
    // ==================================================================
    public static final int REQUEST_LOCAL_ICON_ZIP = 9908;
    public static final int REQUEST_LOCAL_ICON_SINGLE = 9909;
    public static final int REQUEST_LOCAL_ICON_TREE = 9910;
    // round2-c：旧版单一布尔标记 local_icon_seeded_v1 有毒——播种失败
    // （zip 缺失/读一半/注册全灭）也置 true，老用户选择器永远空且永不
    // 重试。改按包版本标记：标记值 = 该包期望条数，且必须与注册表实际
    // 条数同时达标才算播完；任一不达标下次启动/打开选择器自动补播
    // （registerIconFile 按 sha256 去重，补播不产生重复图标）。
    // 新增种子包只需在此加一行（包名 = zip 内目录名，条数 = manifest
    // stickers 条数），老用户增量补播自动覆盖。
    private static final String KEY_ICON_SEEDED_PACK_PREFIX = "local_icon_seeded_pack_v2_";
    private static final String[] ICON_SEED_PACK_NAMES = {"AnimatedEmoji", "HotCherry", "xizimb2"};
    private static final int[] ICON_SEED_PACK_COUNTS = {200, 34, 200};
    private static boolean iconSeedingRunning;
    private static long pendingIconTargetUserId;
    private static Runnable pendingIconDone;
    private JSONObject iconRegistryCache;

    private File iconDir() {
        File dir = new File(ApplicationLoader.applicationContext.getFilesDir(), "localmode-icons");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private synchronized JSONObject loadIconRegistry() {
        if (iconRegistryCache != null) {
            return iconRegistryCache;
        }
        try {
            File file = new File(iconDir(), "registry.json");
            if (file.exists()) {
                iconRegistryCache = new JSONObject(new String(readAllBytes(file), "UTF-8"));
            }
        } catch (Exception ignored) {
        }
        if (iconRegistryCache == null) {
            iconRegistryCache = new JSONObject();
        }
        try {
            if (!iconRegistryCache.has("packs")) {
                iconRegistryCache.put("packs", new JSONArray());
            }
            if (!iconRegistryCache.has("docs")) {
                iconRegistryCache.put("docs", new JSONObject());
            }
        } catch (Exception ignored) {
        }
        return iconRegistryCache;
    }

    private synchronized void saveIconRegistry() {
        try {
            File file = new File(iconDir(), "registry.json");
            FileOutputStream out = new FileOutputStream(file);
            out.write(loadIconRegistry().toString().getBytes("UTF-8"));
            out.close();
        } catch (Exception ignored) {
        }
    }

    private static byte[] readAllBytes(File file) throws Exception {
        InputStream in = new java.io.FileInputStream(file);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        in.close();
        return out.toByteArray();
    }

    private static byte[] readAllBytes(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String iconExt(String name) {
        String lower = name != null ? name.toLowerCase(Locale.US) : "";
        if (lower.endsWith(".tgs")) return "tgs";
        if (lower.endsWith(".webm")) return "webm";
        if (lower.endsWith(".webp")) return "webp";
        if (lower.endsWith(".png")) return "png";
        // round2-c：导入图标补 gif/jpg（渲染走 AnimatedEmojiDrawable 本地分支）。
        if (lower.endsWith(".gif")) return "gif";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "jpg";
        return null;
    }

    private static String iconMime(String ext) {
        if ("tgs".equals(ext)) return "application/x-tgsticker";
        if ("webm".equals(ext)) return "video/webm";
        if ("webp".equals(ext)) return "image/webp";
        if ("gif".equals(ext)) return "image/gif";
        if ("jpg".equals(ext)) return "image/jpeg";
        return "image/png";
    }

    private static boolean validIconBytes(String ext, byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > 2 * 1024 * 1024) {
            return false;
        }
        if ("tgs".equals(ext)) {
            return bytes.length > 2 && (bytes[0] & 0xff) == 0x1f && (bytes[1] & 0xff) == 0x8b;
        }
        if ("webm".equals(ext)) {
            return bytes.length > 4 && (bytes[0] & 0xff) == 0x1a && (bytes[1] & 0xff) == 0x45
                    && (bytes[2] & 0xff) == 0xdf && (bytes[3] & 0xff) == 0xa3;
        }
        return true;
    }

    private synchronized JSONObject findIconPack(String name) {
        try {
            JSONArray packs = loadIconRegistry().getJSONArray("packs");
            for (int i = 0; i < packs.length(); i++) {
                JSONObject pack = packs.getJSONObject(i);
                if (name.equals(pack.optString("name"))) {
                    return pack;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private synchronized JSONObject ensureIconPack(String name, String title, String kind, boolean official) {
        JSONObject pack = findIconPack(name);
        if (pack != null) {
            return pack;
        }
        pack = new JSONObject();
        try {
            pack.put("name", name);
            pack.put("title", title != null ? title : name);
            pack.put("kind", kind != null ? kind : "emoji");
            pack.put("official", official);
            pack.put("docIds", new JSONArray());
            loadIconRegistry().getJSONArray("packs").put(pack);
        } catch (Exception ignored) {
        }
        return pack;
    }

    private synchronized HashSet<String> packShaSnapshot(JSONObject pack) {
        HashSet<String> set = new HashSet<>();
        try {
            JSONObject docs = loadIconRegistry().getJSONObject("docs");
            JSONArray ids = pack.getJSONArray("docIds");
            for (int i = 0; i < ids.length(); i++) {
                JSONObject doc = docs.optJSONObject(String.valueOf(ids.getLong(i)));
                if (doc != null) {
                    set.add(doc.optString("sha256"));
                }
            }
        } catch (Exception ignored) {
        }
        return set;
    }

    // 注册一个图标文件；同包 hash 已存在（快照语义）跳过返回 0。
    private synchronized long registerIconFile(JSONObject pack, String fileName, byte[] bytes,
                                  String alt, int width, int height, HashSet<String> shaSnapshot) {
        try {
            String ext = iconExt(fileName);
            if (ext == null || !validIconBytes(ext, bytes)) {
                return 0;
            }
            String sha = sha256Hex(bytes);
            if (shaSnapshot != null && shaSnapshot.contains(sha)) {
                return 0;
            }
            long docId = nextLocalDocumentId();
            File source = new File(iconDir(), docId + "." + ext);
            FileOutputStream out = new FileOutputStream(source);
            out.write(bytes);
            out.close();
            JSONObject doc = new JSONObject();
            doc.put("mime", iconMime(ext));
            doc.put("ext", ext);
            doc.put("size", bytes.length);
            doc.put("w", width > 0 ? width : ("emoji".equals(pack.optString("kind")) ? 100 : 512));
            doc.put("h", height > 0 ? height : ("emoji".equals(pack.optString("kind")) ? 100 : 512));
            doc.put("alt", alt != null ? alt : "");
            doc.put("kind", pack.optString("kind"));
            doc.put("setName", pack.optString("name"));
            doc.put("sha256", sha);
            loadIconRegistry().getJSONObject("docs").put(String.valueOf(docId), doc);
            pack.getJSONArray("docIds").put(docId);
            restoreIconCacheFile(docId, doc);
            return docId;
        } catch (Exception e) {
            return 0;
        }
    }

    private TLRPC.TL_document buildIconDocument(long docId, JSONObject doc) {
        TLRPC.TL_document document = new TLRPC.TL_document();
        document.id = docId;
        document.access_hash = docId;
        document.file_reference = new byte[0];
        document.date = nowSec();
        document.dc_id = 2;
        document.size = doc.optLong("size");
        document.mime_type = doc.optString("mime", "application/x-tgsticker");
        TLRPC.TL_documentAttributeImageSize size = new TLRPC.TL_documentAttributeImageSize();
        size.w = doc.optInt("w", 100);
        size.h = doc.optInt("h", 100);
        document.attributes.add(size);
        TLRPC.TL_documentAttributeCustomEmoji custom = new TLRPC.TL_documentAttributeCustomEmoji();
        custom.alt = doc.optString("alt", "");
        custom.stickerset = new TLRPC.TL_inputStickerSetEmpty();
        custom.free = true;
        document.attributes.add(custom);
        TLRPC.TL_documentAttributeSticker sticker = new TLRPC.TL_documentAttributeSticker();
        sticker.alt = doc.optString("alt", "");
        sticker.stickerset = new TLRPC.TL_inputStickerSetEmpty();
        document.attributes.add(sticker);
        // round2-c：filename 属性对所有格式都加。FileLoader.getAttachFileName
        // 靠 filename 后缀拼缓存文件名（2_<id>.<ext>），无后缀时
        // getExtensionByMimeType 只认 mp4/mkv/ogg，webm/webp/png 图标的
        // 缓存文件名会丢后缀，与预置文件对不上、渲染空白。
        String ext = doc.optString("ext", "tgs");
        TLRPC.TL_documentAttributeFilename filename = new TLRPC.TL_documentAttributeFilename();
        filename.file_name = ("tgs".equals(ext) ? "AnimatedSticker." : "sticker.") + ext;
        document.attributes.add(filename);
        if ("webm".equals(ext)) {
            // 视频贴纸/自定义表情的原生形态带 Video 属性（宽高/时长），
            // 缺它时部分渲染/播放路径按普通文件处理。
            TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
            video.w = size.w;
            video.h = size.h;
            video.duration = 0;
            video.supports_streaming = true;
            document.attributes.add(video);
        }
        // localPath 是 TLRPC.Document 的本地字段（不序列化）：置源文件路径后
        // FileLoader.getPathToAttach(document) 与本地 loadFile 直接命中源文件，
        // 不依赖缓存目录副本是否被清。消息落盘重读后该字段为空，靠
        // restoreIconCacheFile 预置的双目录副本兜底。
        File source = new File(iconDir(), docId + "." + ext);
        if (source.exists()) {
            document.localPath = source.getAbsolutePath();
        }
        return document;
    }

    private void restoreIconCacheFile(long docId, JSONObject doc) {
        try {
            File source = new File(iconDir(), docId + "." + doc.optString("ext", "tgs"));
            if (!source.exists() || source.length() == 0) {
                return;
            }
            // round2-c：双目录预置。旧版只写 getPathToAttach(doc,null,false,true)
            // = MEDIA_DIR_DOCUMENT/VIDEO，而 ImageLoader 对 cacheType!=0 的
            // AnimatedEmoji 先查 MEDIA_DIR_CACHE/<2_id.ext>，查不到才走
            // FileLoader.loadFile 本地分支；两处都预置后任一路径直接命中，
            // 不再依赖 fileDidLoaded 回调时序。目录按 FileLoader 同口径：
            // video/webm -> VIDEO，其余 -> DOCUMENT，另加 CACHE。
            TLRPC.TL_document document = buildIconDocument(docId, doc);
            String fileName = FileLoader.getAttachFileName(document);
            int storeType = "video/webm".equals(document.mime_type)
                    ? FileLoader.MEDIA_DIR_VIDEO : FileLoader.MEDIA_DIR_DOCUMENT;
            copyFileIfNeeded(source, new File(FileLoader.getDirectory(storeType), fileName));
            copyFileIfNeeded(source, new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), fileName));
        } catch (Exception ignored) {
        }
    }

    private static void copyFileIfNeeded(File source, File target) {
        try {
            if (source == null || target == null || !source.exists() || source.length() == 0) {
                return;
            }
            if (target.exists() && target.length() == source.length()) {
                return;
            }
            if (target.getParentFile() != null) {
                target.getParentFile().mkdirs();
            }
            InputStream in = new java.io.FileInputStream(source);
            FileOutputStream out = new FileOutputStream(target);
            byte[] buffer = new byte[32768];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.close();
            in.close();
        } catch (Exception ignored) {
        }
    }

    // 启动/导入后全量重喂 fetcher + 补缓存文件（幂等）。
    // round2-c 根因修复：EmojiDocumentFetcher.processDocuments 有主线程门
    // （checkThread，非主线程静默 return），旧版播种线程直接调用等于没喂；
    // 列表/顶栏/资料页用 set(documentId) 走 fetcher，缓存未命中就去查
    // animated_emoji 库（本地图标从未入库）再发网络请求（本地总闸静默
    // 丢弃、无回调），图标永远空白。改切主线程喂入，processDocuments
    // 同时会回调已在等待的 drawable。
    public void refreshIconDocuments() {
        try {
            ArrayList<TLRPC.Document> documents = new ArrayList<>();
            synchronized (this) {
                JSONObject docs = loadIconRegistry().getJSONObject("docs");
                Iterator<String> keys = docs.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    long docId = Long.parseLong(key);
                    JSONObject doc = docs.getJSONObject(key);
                    restoreIconCacheFile(docId, doc);
                    documents.add(buildIconDocument(docId, doc));
                }
            }
            if (!documents.isEmpty()) {
                final ArrayList<TLRPC.Document> documentsFinal = documents;
                AndroidUtilities.runOnUIThread(() ->
                        AnimatedEmojiDrawable.getDocumentFetcher(currentAccount)
                                .processDocuments(documentsFinal));
            }
        } catch (Exception ignored) {
        }
    }

    // ==================================================================
    // offline-audit impl2 第二层：贴纸种子（复用图标注册表）
    // AnimatedEmoji/HotCherry 及用户导入包的注册表文档直接组装成
    // TL_messages_stickerSet，供 MediaDataController 本地 loadStickers
    // 合并进贴纸面板；文件已由 registerIconFile 落 iconDir 并预置
    // FileLoader 缓存路径，渲染/发送走原生 document 路径。
    // set id 用 LOCAL_ID_BASE+8亿段按包名稳定派生，不与用户/群/
    // 文档 id 段（+9亿）冲突；重启后同一包 id 不变，卸载记录可持久。
    // ==================================================================
    private boolean stickerSeedCacheRestored;

    public static long localStickerSetId(String packName) {
        return LOCAL_ID_BASE + 800_000_000L + (packName != null ? (packName.hashCode() & 0xFFFFFF) : 0);
    }

    public synchronized ArrayList<TLRPC.TL_messages_stickerSet> buildLocalStickerSets() {
        ArrayList<TLRPC.TL_messages_stickerSet> result = new ArrayList<>();
        try {
            JSONObject registry = loadIconRegistry();
            JSONObject docs = registry.getJSONObject("docs");
            JSONArray packs = registry.getJSONArray("packs");
            for (int i = 0; i < packs.length(); i++) {
                JSONObject pack = packs.getJSONObject(i);
                JSONArray docIds = pack.optJSONArray("docIds");
                if (docIds == null || docIds.length() == 0) {
                    continue;
                }
                String packName = pack.optString("name", "local" + i);
                long setId = localStickerSetId(packName);
                TLRPC.TL_messages_stickerSet stickerSet = new TLRPC.TL_messages_stickerSet();
                TLRPC.TL_stickerSet set = new TLRPC.TL_stickerSet();
                set.id = setId;
                set.access_hash = setId;
                set.title = pack.optString("title", packName);
                set.short_name = "local_" + packName.toLowerCase(Locale.US);
                set.installed = true;
                set.archived = false;
                set.official = pack.optBoolean("official", false);
                set.emojis = "emoji".equals(pack.optString("kind"));
                set.masks = false;
                set.thumb_dc_id = 2;
                stickerSet.set = set;
                HashMap<String, TLRPC.TL_stickerPack> packsByAlt = new HashMap<>();
                int hash = 0;
                for (int j = 0; j < docIds.length() && stickerSet.documents.size() < 200; j++) {
                    long docId = docIds.getLong(j);
                    JSONObject doc = docs.optJSONObject(String.valueOf(docId));
                    if (doc == null) {
                        continue;
                    }
                    if (!stickerSeedCacheRestored) {
                        restoreIconCacheFile(docId, doc);
                    }
                    TLRPC.TL_document document = buildIconDocument(docId, doc);
                    for (int a = 0; a < document.attributes.size(); a++) {
                        TLRPC.DocumentAttribute attribute = document.attributes.get(a);
                        if (attribute instanceof TLRPC.TL_documentAttributeSticker
                                || attribute instanceof TLRPC.TL_documentAttributeCustomEmoji) {
                            TLRPC.TL_inputStickerSetID input = new TLRPC.TL_inputStickerSetID();
                            input.id = setId;
                            input.access_hash = setId;
                            attribute.stickerset = input;
                        }
                    }
                    stickerSet.documents.add(document);
                    String alt = doc.optString("alt", "");
                    if (alt.length() == 0) {
                        alt = "\u2B50";
                    }
                    TLRPC.TL_stickerPack stickerPack = packsByAlt.get(alt);
                    if (stickerPack == null) {
                        stickerPack = new TLRPC.TL_stickerPack();
                        stickerPack.emoticon = alt;
                        packsByAlt.put(alt, stickerPack);
                        stickerSet.packs.add(stickerPack);
                    }
                    stickerPack.documents.add(docId);
                    hash = hash * 31 + (int) (docId ^ (docId >>> 32));
                }
                if (stickerSet.documents.isEmpty()) {
                    continue;
                }
                set.count = stickerSet.documents.size();
                set.hash = hash;
                result.add(stickerSet);
            }
            stickerSeedCacheRestored = true;
        } catch (Exception ignored) {
        }
        return result;
    }

    // 按 alt（表情）找注册表文档，供本地反应图标/选择器复用真实动画文件。
    public synchronized TLRPC.Document getLocalIconDocumentByAlt(String alt) {
        if (alt == null) {
            return null;
        }
        try {
            String wanted = alt.replace("\uFE0F", "");
            JSONObject docs = loadIconRegistry().getJSONObject("docs");
            Iterator<String> keys = docs.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject doc = docs.getJSONObject(key);
                if (wanted.equals(doc.optString("alt", "").replace("\uFE0F", ""))) {
                    long docId = Long.parseLong(key);
                    restoreIconCacheFile(docId, doc);
                    return buildIconDocument(docId, doc);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // round2-c：按 id 取注册表文档，供 AnimatedEmojiDrawable fetcher 本地
    // 直达（重启后、播种未完、缓存被清时 set(documentId) 也能拿到 document，
    // 不再等网络回调）。顺带补双目录缓存文件。
    public synchronized TLRPC.Document getLocalIconDocumentById(long docId) {
        try {
            JSONObject doc = loadIconRegistry().getJSONObject("docs")
                    .optJSONObject(String.valueOf(docId));
            if (doc == null) {
                return null;
            }
            restoreIconCacheFile(docId, doc);
            return buildIconDocument(docId, doc);
        } catch (Exception ignored) {
            return null;
        }
    }

    public synchronized ArrayList<Long> getLocalIconDocumentIds(int limit) {
        ArrayList<Long> result = new ArrayList<>();
        try {
            JSONArray packs = loadIconRegistry().getJSONArray("packs");
            for (int i = 0; i < packs.length() && result.size() < limit; i++) {
                JSONArray docIds = packs.getJSONObject(i).optJSONArray("docIds");
                if (docIds == null) {
                    continue;
                }
                for (int j = 0; j < docIds.length() && result.size() < limit; j++) {
                    result.add(docIds.getLong(j));
                }
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    // 注册表中某包实际有效条数（doc 记录存在且源文件还在）。
    private synchronized int iconPackDocCount(String packName) {
        try {
            JSONObject pack = findIconPack(packName);
            if (pack == null) {
                return 0;
            }
            JSONObject docs = loadIconRegistry().getJSONObject("docs");
            JSONArray ids = pack.optJSONArray("docIds");
            if (ids == null) {
                return 0;
            }
            int count = 0;
            for (int i = 0; i < ids.length(); i++) {
                long docId = ids.getLong(i);
                JSONObject doc = docs.optJSONObject(String.valueOf(docId));
                if (doc != null && new File(iconDir(),
                        docId + "." + doc.optString("ext", "tgs")).exists()) {
                    count++;
                }
            }
            return count;
        } catch (Exception ignored) {
            return 0;
        }
    }

    // 官方种子包是否全部播完（标记与实际条数双达标）。
    private boolean iconSeedComplete() {
        for (int i = 0; i < ICON_SEED_PACK_NAMES.length; i++) {
            if (getPrefs().getInt(KEY_ICON_SEEDED_PACK_PREFIX + ICON_SEED_PACK_NAMES[i], 0)
                    < ICON_SEED_PACK_COUNTS[i]
                    || iconPackDocCount(ICON_SEED_PACK_NAMES[i]) < ICON_SEED_PACK_COUNTS[i]) {
                return false;
            }
        }
        return true;
    }

    public void ensureIconSeededAsync() {
        ensureIconSeededAsync(null);
    }

    // round2-c：增量补播。全部播完时只重喂 fetcher（不读 zip）；
    // 任一包未达标（新装/旧版毒标记/新增 xizimb2/注册表被清）才读 zip
    // 逐包补齐，补完一包才给该包置标记，失败不置、下次自动重试。
    // onDone 在 UI 线程回调（选择器补播完刷新用），可为 null。
    public void ensureIconSeededAsync(Runnable onDone) {
        synchronized (LocalMode.class) {
            if (iconSeedingRunning) {
                if (onDone != null) {
                    // 已有播种在跑：等它结束再回调，避免选择器空等/重复播。
                    new Thread(() -> {
                        while (true) {
                            synchronized (LocalMode.class) {
                                if (!iconSeedingRunning) {
                                    break;
                                }
                            }
                            try {
                                Thread.sleep(200);
                            } catch (Exception ignored) {
                                break;
                            }
                        }
                        AndroidUtilities.runOnUIThread(onDone);
                    }).start();
                }
                return;
            }
            iconSeedingRunning = true;
        }
        new Thread(() -> {
            try {
                if (!iconSeedComplete()) {
                    HashMap<String, byte[]> seedFiles = loadIconSeedZip();
                    for (int i = 0; i < ICON_SEED_PACK_NAMES.length; i++) {
                        String packName = ICON_SEED_PACK_NAMES[i];
                        if (iconPackDocCount(packName) < ICON_SEED_PACK_COUNTS[i]) {
                            seedIconPackFromAssets(packName, seedFiles);
                        }
                        if (iconPackDocCount(packName) >= ICON_SEED_PACK_COUNTS[i]) {
                            getPrefs().edit().putInt(
                                    KEY_ICON_SEEDED_PACK_PREFIX + packName,
                                    ICON_SEED_PACK_COUNTS[i]).commit();
                        }
                    }
                    saveIconRegistry();
                }
                refreshIconDocuments();
            } catch (Exception ignored) {
            } finally {
                synchronized (LocalMode.class) {
                    iconSeedingRunning = false;
                }
                if (onDone != null) {
                    AndroidUtilities.runOnUIThread(onDone);
                }
            }
        }).start();
    }

    // 官方种子单 zip asset（assets/localmode-icons.zip，内含
    // AnimatedEmoji/、HotCherry/、xizimb2/ 三目录）：一次读入内存按条目名
    // 索引，三包播种共用、播完即释放；zip 缺失/损坏返回已读到的部分
    // （可为空），静默跳过不影响进主界面，导入路仍可用；未达标包不置
    // 标记，下次启动/打开选择器自动重试（round2-c）。
    private HashMap<String, byte[]> loadIconSeedZip() {
        HashMap<String, byte[]> files = new HashMap<>();
        try {
            Context context = ApplicationLoader.applicationContext;
            InputStream in = context.getAssets().open("localmode-icons.zip");
            ZipInputStream zip = new ZipInputStream(in);
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null && files.size() < 800) {
                String name = entry.getName();
                String base = name.substring(name.lastIndexOf('/') + 1);
                boolean seedPackEntry = false;
                for (String packName : ICON_SEED_PACK_NAMES) {
                    if (name.startsWith(packName + "/")) {
                        seedPackEntry = true;
                        break;
                    }
                }
                if (entry.isDirectory() || base.length() == 0 || base.startsWith("._")
                        || name.contains("__MACOSX") || name.contains("..")
                        || !seedPackEntry) {
                    continue;
                }
                if ("manifest.json".equals(base) || iconExt(base) != null) {
                    files.put(name, readAllBytes(zip));
                }
            }
            zip.close();
            in.close();
        } catch (Exception ignored) {
            // assets 种子缺失不许影响进主界面；导入路仍可用。
        }
        return files;
    }

    private void seedIconPackFromAssets(String packName, HashMap<String, byte[]> seedFiles) {
        try {
            byte[] manifestBytes = seedFiles.get(packName + "/manifest.json");
            if (manifestBytes == null) {
                return;
            }
            JSONObject manifest = new JSONObject(new String(manifestBytes, "UTF-8"));
            String kind = "custom_emoji".equals(manifest.optString("sticker_type")) ? "emoji" : "stickers";
            JSONObject pack = ensureIconPack(packName, manifest.optString("title", packName), kind, true);
            HashSet<String> snapshot = packShaSnapshot(pack);
            JSONArray stickers = manifest.optJSONArray("stickers");
            if (stickers == null) {
                return;
            }
            for (int i = 0; i < stickers.length() && i < 500; i++) {
                JSONObject item = stickers.getJSONObject(i);
                String file = item.optString("file");
                if (file.length() == 0 || file.contains("/")) {
                    continue;
                }
                byte[] bytes = seedFiles.get(packName + "/" + file);
                if (bytes == null) {
                    continue;
                }
                long registeredId = registerIconFile(pack, file, bytes, item.optString("emoji", ""),
                        item.optInt("width", 0), item.optInt("height", 0), snapshot);
                if (registeredId != 0) {
                    // 快照随注册更新：manifest 内同文件重复出现也不重复注册。
                    snapshot.add(sha256Hex(bytes));
                }
            }
        } catch (Exception ignored) {
            // assets 种子缺失不许影响进主界面；导入路仍可用。
        }
    }

    // TLRPC.EmojiStatus 抽象类只有 until；document_id 在子类
    // TL_emojiStatus（含 layer197 子类）/ TL_emojiStatusCollectible 上，
    // TL_emojiStatusEmpty 等无此字段，统一经此取，取不到回 0。
    private static long getEmojiStatusDocId(TLRPC.EmojiStatus status) {
        if (status instanceof TLRPC.TL_emojiStatus) {
            return ((TLRPC.TL_emojiStatus) status).document_id;
        }
        if (status instanceof TLRPC.TL_emojiStatusCollectible) {
            return ((TLRPC.TL_emojiStatusCollectible) status).document_id;
        }
        return 0;
    }

    // round5：图标/头像设完立刻显示的保险。真机实证设完回主页仍
    // 旧星标、大退重进才新：通知发出时列表页可能正 paused
    // （updateVisibleRows 直接 return），或图标 document 还没喂进
    // fetcher、格子先按星标画下后无人再刷。故除即时通知外，
    // 350ms/1200ms 各重发一轮，覆盖回列表与 fetcher 就绪两个
    // 时点；重发只是刷新通知，不改数据，无副作用。
    private void postDelayedInterfaceRefresh(final int mask, final TLRPC.User user) {
        for (long delay : new long[]{350, 1200}) {
            AndroidUtilities.runOnUIThread(() -> {
                if (user != null) {
                    NotificationCenter.getInstance(currentAccount).postNotificationName(
                            NotificationCenter.userEmojiStatusUpdated, user);
                }
                NotificationCenter.getInstance(currentAccount).postNotificationName(
                        NotificationCenter.updateInterfaces, mask);
            }, delay);
        }
    }

    public boolean setUserEmojiStatus(long userId, long docId) {
        try {
            MessagesController controller = MessagesController.getInstance(currentAccount);
            TLRPC.User user = controller.getUser(userId);
            if (user == null && userId == selfId()) {
                user = UserConfig.getInstance(currentAccount).getCurrentUser();
            }
            if (user == null) {
                return false;
            }
            if (docId != 0) {
                TLRPC.TL_emojiStatus status = new TLRPC.TL_emojiStatus();
                status.document_id = docId;
                user.emoji_status = status;
                user.premium = true; // 列表行原生 premium 门，官方语义
            } else {
                user.emoji_status = null;
            }
            if (user.access_hash == 0) {
                user.access_hash = user.id;
            }
            fixUserFlags(user);
            controller.putUser(user, false);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(user);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, new ArrayList<>(), true, false);
            if (userId == selfId()) {
                syncSelfUser(user);
            }
            // round2-c：先把图标 document 喂进 fetcher（主线程）再发刷新
            // 通知，列表/顶栏/资料页收到通知时 set(documentId) 能直接命中。
            if (docId != 0) {
                TLRPC.Document iconDocument = getLocalIconDocumentById(docId);
                if (iconDocument != null) {
                    ArrayList<TLRPC.Document> iconDocuments = new ArrayList<>();
                    iconDocuments.add(iconDocument);
                    // round5：同步喂 fetcher（本方法在主线程被调），
                    // 旧版 runOnUIThread 排队在通知之后，格子收到
                    // 通知时 document 未就绪先画星标且不再刷。
                    AnimatedEmojiDrawable.getDocumentFetcher(currentAccount)
                            .processDocuments(iconDocuments);
                }
            }
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.userEmojiStatusUpdated, user);
            NotificationCenter.getInstance(currentAccount).postNotificationName(
                    NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_EMOJI_STATUS
                    | MessagesController.UPDATE_MASK_NAME);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
            if (userId == selfId()) {
                NotificationCenter.getInstance(currentAccount).postNotificationName(
                        NotificationCenter.currentUserPremiumStatusChanged);
            }
            postDelayedInterfaceRefresh(MessagesController.UPDATE_MASK_EMOJI_STATUS
                    | MessagesController.UPDATE_MASK_NAME, user);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void deleteIconPack(JSONObject pack) {
        try {
            if (pack.optBoolean("official")) {
                return;
            }
            HashSet<Long> deleted = new HashSet<>();
            JSONArray ids = pack.getJSONArray("docIds");
            JSONObject docs = loadIconRegistry().getJSONObject("docs");
            for (int i = 0; i < ids.length(); i++) {
                long docId = ids.getLong(i);
                deleted.add(docId);
                JSONObject doc = docs.optJSONObject(String.valueOf(docId));
                if (doc != null) {
                    // round2-c：源文件 + 双目录副本一并删（buildIconDocument
                    // 现带 localPath，getPathToAttach 会指回源文件，不能再用）。
                    TLRPC.TL_document document = buildIconDocument(docId, doc);
                    String fileName = FileLoader.getAttachFileName(document);
                    new File(iconDir(), docId + "." + doc.optString("ext", "tgs")).delete();
                    new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_DOCUMENT), fileName).delete();
                    new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_VIDEO), fileName).delete();
                    new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), fileName).delete();
                    docs.remove(String.valueOf(docId));
                }
            }
            JSONArray packs = loadIconRegistry().getJSONArray("packs");
            for (int i = packs.length() - 1; i >= 0; i--) {
                if (pack.optString("name").equals(packs.getJSONObject(i).optString("name"))) {
                    packs.remove(i);
                }
            }
            saveIconRegistry();
            for (TLRPC.User user : MessagesController.getInstance(currentAccount).getUsers().values()) {
                if (user != null && user.emoji_status != null
                        && deleted.contains(getEmojiStatusDocId(user.emoji_status))) {
                    setUserEmojiStatus(user.id, 0);
                }
            }
        } catch (Exception ignored) {
        }
    }

    // 导入入口（仅调试模式可达：选择器内三钮）。type: 0=zip 1=单文件 2=文件夹
    public void startIconImport(BaseFragment fragment, int type, long targetUserId, Runnable onDone) {
        if (fragment == null) {
            return;
        }
        pendingIconTargetUserId = targetUserId;
        pendingIconDone = onDone;
        Intent intent;
        int requestCode;
        if (type == 2) {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            requestCode = REQUEST_LOCAL_ICON_TREE;
        } else {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(type == 0 ? "application/zip" : "*/*");
            requestCode = type == 0 ? REQUEST_LOCAL_ICON_ZIP : REQUEST_LOCAL_ICON_SINGLE;
        }
        fragment.startActivityForResult(intent, requestCode);
    }

    public boolean handleIconActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_LOCAL_ICON_ZIP && requestCode != REQUEST_LOCAL_ICON_SINGLE
                && requestCode != REQUEST_LOCAL_ICON_TREE) {
            return false;
        }
        Runnable onDone = pendingIconDone;
        pendingIconDone = null;
        if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            Context context = ApplicationLoader.applicationContext;
            new Thread(() -> {
                String result;
                try {
                    if (requestCode == REQUEST_LOCAL_ICON_ZIP) {
                        result = importIconZip(uri);
                    } else if (requestCode == REQUEST_LOCAL_ICON_TREE) {
                        result = importIconTree(uri);
                    } else {
                        result = importIconSingle(uri);
                    }
                } catch (Exception e) {
                    result = "导入失败";
                }
                saveIconRegistry();
                refreshIconDocuments();
                String message = result;
                AndroidUtilities.runOnUIThread(() -> {
                    if (context != null) {
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
                    }
                    if (onDone != null) {
                        onDone.run();
                    }
                });
            }).start();
        } else if (onDone != null) {
            onDone.run();
        }
        return true;
    }

    private String importIconSingle(Uri uri) throws Exception {
        Context context = ApplicationLoader.applicationContext;
        String name = queryDisplayName(uri);
        if (name == null || iconExt(name) == null) {
            return "只支持 .tgs/.webm/.webp/.png 单文件";
        }
        InputStream in = context.getContentResolver().openInputStream(uri);
        byte[] bytes = readAllBytes(in);
        in.close();
        JSONObject pack = ensureIconPack("LocalSingleFiles", "单个文件", "emoji", false);
        long docId = registerIconFile(pack, name, bytes, "", 100, 100, packShaSnapshot(pack));
        return docId != 0 ? "已导入单个文件" : "文件无效或已存在";
    }

    private String queryDisplayName(Uri uri) {
        try {
            android.database.Cursor cursor = ApplicationLoader.applicationContext
                    .getContentResolver().query(uri, null, null, null, null);
            if (cursor != null) {
                String name = null;
                if (cursor.moveToFirst()) {
                    int index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (index >= 0) {
                        name = cursor.getString(index);
                    }
                }
                cursor.close();
                return name;
            }
        } catch (Exception ignored) {
        }
        return uri.getLastPathSegment();
    }

    // zip/文件夹共用：manifest.json + 图标文件 map（裸文件名防 zip-slip）。
    private String importIconPackFiles(HashMap<String, byte[]> files) throws Exception {
        byte[] manifestBytes = files.get("manifest.json");
        if (manifestBytes == null) {
            return "包内缺少 manifest.json";
        }
        JSONObject manifest = new JSONObject(new String(manifestBytes, "UTF-8"));
        String setName = manifest.optString("set_name", "ImportedPack");
        String kind = "custom_emoji".equals(manifest.optString("sticker_type")) ? "emoji" : "stickers";
        JSONObject existing = findIconPack(setName);
        if (existing != null && existing.optBoolean("official")) {
            setName = setName + "_imported";
            existing = findIconPack(setName);
        }
        JSONObject pack = ensureIconPack(setName, manifest.optString("title", setName), kind, false);
        HashSet<String> snapshot = packShaSnapshot(pack);
        JSONArray stickers = manifest.optJSONArray("stickers");
        int added = 0;
        if (stickers != null) {
            for (int i = 0; i < stickers.length() && i < 500; i++) {
                JSONObject item = stickers.getJSONObject(i);
                String file = item.optString("file");
                byte[] bytes = files.get(file);
                if (bytes != null && registerIconFile(pack, file, bytes,
                        item.optString("emoji", ""), item.optInt("width", 0),
                        item.optInt("height", 0), snapshot) != 0) {
                    added++;
                }
            }
        }
        return "已导入 " + added + " 个图标（同名包只补没有的）";
    }

    private String importIconZip(Uri uri) throws Exception {
        Context context = ApplicationLoader.applicationContext;
        HashMap<String, byte[]> files = new HashMap<>();
        InputStream in = context.getContentResolver().openInputStream(uri);
        ZipInputStream zip = new ZipInputStream(in);
        ZipEntry entry;
        while ((entry = zip.getNextEntry()) != null && files.size() < 600) {
            String name = entry.getName();
            String base = name.substring(name.lastIndexOf('/') + 1);
            if (entry.isDirectory() || base.length() == 0 || base.startsWith("._")
                    || name.contains("__MACOSX")) {
                continue;
            }
            if ("manifest.json".equals(base) || iconExt(base) != null) {
                files.put(base, readAllBytes(zip));
            }
        }
        zip.close();
        in.close();
        return importIconPackFiles(files);
    }

    private String importIconTree(Uri treeUri) throws Exception {
        Context context = ApplicationLoader.applicationContext;
        HashMap<String, byte[]> files = new HashMap<>();
        String rootId = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
        collectTreeFiles(context, treeUri, rootId, files, 0);
        return importIconPackFiles(files);
    }

    private void collectTreeFiles(Context context, Uri treeUri, String documentId,
                                  HashMap<String, byte[]> files, int depth) {
        if (depth > 3 || files.size() >= 600) {
            return;
        }
        Uri childrenUri = android.provider.DocumentsContract
                .buildChildDocumentsUriUsingTree(treeUri, documentId);
        android.database.Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(childrenUri, new String[]{
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null);
            if (cursor == null) {
                return;
            }
            while (cursor.moveToNext()) {
                String childId = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    collectTreeFiles(context, treeUri, childId, files, depth + 1);
                } else if ("manifest.json".equals(name) || iconExt(name) != null) {
                    Uri docUri = android.provider.DocumentsContract
                            .buildDocumentUriUsingTree(treeUri, childId);
                    InputStream in = context.getContentResolver().openInputStream(docUri);
                    files.put(name, readAllBytes(in));
                    in.close();
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    /**
     * round3：状态图标选择器换官方原生 SelectAnimatedEmojiDialog
     * （TYPE_EMOJI_STATUS，顶部标签页按包切换、网格 RecyclerView
     * 回收分批渲染，434 格不一次全建）。数据源全本地：
     * MediaDataController.loadStickers(TYPE_EMOJIPACKS) 合并种子包
     * （AnimatedEmoji/HotCherry/xizimb2/导入包，见
     * mergeLocalSeedStickerSets），默认状态集与 recent/default
     * statuses 亦本地应答；选择器监听 stickersDidLoad 自动刷新，
     * 标签页切换走原生 EmojiTabsStrip。
     * 旧自制弹窗根因（xizimb2 200 不显示）：官方图标合并成一列
     * 434 个，xizimb2 按播种顺序排在 AnimatedEmoji+HotCherry
     * 234 个之后，且网格每批只建 120 格要点两次「更多」才轮到，
     * 用户滑动看到的全是前段 tgs；webm 格子亦无 alt 兜底外
     * 的独立标签。原生按包分标签页后 xizimb2 独立一页直达。
     * 导入入口不在原生界面内，移至 showIconImportMenu
     * （改资料对话框「导入图标包」钮 + 设置页行）。
     */
    public interface LongCallback {
        void accept(long value);
    }

    public void showEmojiStatusPicker(BaseFragment fragment, long targetUserId, Runnable onDone) {
        TLRPC.User target = MessagesController.getInstance(currentAccount).getUser(targetUserId);
        long currentDocId = target != null ? getEmojiStatusDocId(target.emoji_status) : 0;
        showEmojiStatusPickerForResult(fragment, currentDocId, docId -> {
            setUserEmojiStatus(targetUserId, docId);
            if (onDone != null) {
                onDone.run();
            }
        });
    }

    // round5：回调版选择器（新建联系人时人还没建，先选图标存
    // docId，添加时一并落盘）。打开法与 round4 完全一致。
    public void showEmojiStatusPickerForResult(BaseFragment fragment, long currentDocId,
                                               LongCallback callback) {
        Activity activity = fragment != null ? fragment.getParentActivity() : null;
        if (activity == null) {
            if (callback != null) {
                callback.accept(currentDocId);
            }
            return;
        }
        // round4：点下去立刻开，绝不等种子播种。旧版未播完先等
        // ensureIconSeededAsync 回调再开，播种慢/卡时点完毫无反应
        // （真机实证卡死）。补播改后台跑，选择器监听 stickersDidLoad
        // 自动刷新，播完新包自己进标签页。
        if (!iconSeedComplete()) {
            // 播完重喂包列表并发 stickersDidLoad，已打开的选择器
            // 自动刷新标签页（它监听该通知）。
            ensureIconSeededAsync(() -> MediaDataController.getInstance(currentAccount)
                    .loadStickers(MediaDataController.TYPE_EMOJIPACKS, true, false));
        }
        refreshIconDocuments();
        MediaDataController mediaDataController = MediaDataController.getInstance(currentAccount);
        mediaDataController.loadStickers(MediaDataController.TYPE_EMOJIPACKS, true, false);
        mediaDataController.getStickerSet(new TLRPC.TL_inputStickerSetEmojiDefaultStatuses(), false);
        mediaDataController.fetchEmojiStatuses(0, true);
        mediaDataController.fetchEmojiStatuses(1, true);
        final SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow[] popup =
                new SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow[1];
        final boolean[] pickerSelected = new boolean[1];
        // round4：接法逐项对齐官方 ProfileActivity.showStatusSelect：
        // emojiX 给弹窗内气泡尖的横坐标（旧版传 null 无尖），
        // 下面用 showAsDropDown 打开（旧版 showAtLocation 是卡死
        // 根因，见下方注释）。
        int popupWidth = (int) Math.min(AndroidUtilities.dp(340 - 16),
                AndroidUtilities.displaySize.x * .95f);
        SelectAnimatedEmojiDialog picker = new SelectAnimatedEmojiDialog(fragment, activity, true,
                popupWidth / 2,
                SelectAnimatedEmojiDialog.TYPE_EMOJI_STATUS, true, fragment.getResourceProvider(), 16) {
            @Override
            protected boolean willApplyEmoji(View view, Long documentId, TLRPC.Document document,
                                             TL_stars.TL_starGiftUnique gift, Integer until) {
                return gift == null;
            }

            @Override
            protected void onEmojiSelected(View view, Long documentId, TLRPC.Document document,
                                           TL_stars.TL_starGiftUnique gift, Integer until) {
                pickerSelected[0] = true;
                if (popup[0] != null) {
                    popup[0].dismiss();
                }
                if (callback != null) {
                    callback.accept(documentId != null ? documentId : 0);
                }
            }
        };
        picker.setSelected(currentDocId != 0 ? currentDocId : null);
        popup[0] = new SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow(
                picker, LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT);
        // round5：没选直接关选择器也要回调（新建表单藏起等它，
        // 不回调表单回不来）；已选时 onEmojiSelected 先置位防重入。
        popup[0].setOnDismissListener(() -> {
            if (!pickerSelected[0] && callback != null) {
                callback.accept(currentDocId);
            }
        });
        View anchor = fragment.getFragmentView();
        if (anchor == null) {
            anchor = activity.getWindow().getDecorView();
        }
        // round4 根因修复：SelectAnimatedEmojiDialogWindow 只有
        // showAsDropDown 三个重载会 registerListener → 调
        // picker.onShow() 启动展开动画（scaleX/scaleY 从 0 到 1，
        // contentView 的 clip outline 按 scale 算）；showAtLocation
        // 重载只 unregisterListener、永不 onShow，scale 停在 0，
        // 弹窗整块被裁成零面积——点完对话框关了、选择器看不见，
        // 与真机视频一致。官方 ProfileActivity 亦用 showAsDropDown。
        // 位置按屏幕居中换算成相对 anchor 左上角的偏移。
        final View finalAnchor = anchor;
        Runnable showPicker = () -> {
            try {
                int[] loc = new int[2];
                finalAnchor.getLocationOnScreen(loc);
                int xoff = (AndroidUtilities.displaySize.x - popupWidth) / 2 - loc[0];
                int popupHeight = (int) Math.min(AndroidUtilities.dp(410 - 16),
                        AndroidUtilities.displaySize.y * .75f);
                int yoff = (AndroidUtilities.displaySize.y - popupHeight) / 2 - loc[1];
                popup[0].showAsDropDown(finalAnchor, xoff, yoff, Gravity.TOP | Gravity.LEFT);
                popup[0].dimBehind();
            } catch (Exception e) {
                Toast.makeText(activity, "图标选择器打开失败", Toast.LENGTH_SHORT).show();
            }
        };
        if (anchor.getWindowToken() != null) {
            showPicker.run();
        } else {
            // anchor 还没挂上窗口（改资料对话框刚关的时序）时等它
            // attach 后再开，避免 BadToken 静默失败。
            anchor.post(showPicker);
        }
    }

    /**
     * round3：图标导入/管理菜单（原自制选择器内的导入三钮与长按
     * 删包，迁出原生选择器后在此保留，功能不丢）。导入完成自动
     * 重开原生选择器；删包仅非官方包。
     */
    public void showIconImportMenu(BaseFragment fragment, long targetUserId, Runnable onDone) {
        Activity activity = fragment != null ? fragment.getParentActivity() : null;
        if (activity == null) {
            return;
        }
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();
        String[] importLabels = {"导入压缩包", "导入文件夹", "导入单文件"};
        int[] importTypes = {0, 2, 1};
        for (int i = 0; i < importLabels.length; i++) {
            final int type = importTypes[i];
            labels.add(importLabels[i]);
            actions.add(() -> startIconImport(fragment, type, targetUserId, () -> {
                MediaDataController.getInstance(currentAccount)
                        .loadStickers(MediaDataController.TYPE_EMOJIPACKS, true, false);
                showEmojiStatusPicker(fragment, targetUserId, onDone);
            }));
        }
        try {
            JSONArray packs = loadIconRegistry().getJSONArray("packs");
            for (int i = 0; i < packs.length(); i++) {
                final JSONObject pack = packs.getJSONObject(i);
                if (pack.optBoolean("official")) {
                    continue;
                }
                labels.add("删除图标包：" + pack.optString("title", pack.optString("name")));
                actions.add(() -> new AlertDialog.Builder(activity)
                        .setTitle("删除图标包")
                        .setMessage("该包全部图标将被删除，正在使用这些图标的人会同时失去图标。")
                        .setPositiveButton("删除", (d, w) -> {
                            deleteIconPack(pack);
                            MediaDataController.getInstance(currentAccount)
                                    .loadStickers(MediaDataController.TYPE_EMOJIPACKS, true, false);
                            if (onDone != null) {
                                onDone.run();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show());
            }
        } catch (Exception ignored) {
        }
        new AlertDialog.Builder(activity)
                .setTitle("导入图标包")
                .setItems(labels.toArray(new CharSequence[0]),
                        (d, which) -> actions.get(which).run())
                .setNegativeButton("取消", null)
                .show();
    }
    public void showLocalUnavailable(Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        if (isNormalMode()) {
            showBannedDialog(activity);
        } else {
            Toast.makeText(activity, "本地模式不可用", Toast.LENGTH_SHORT).show();
        }
    }

    public void showLocalUnavailable(BaseFragment fragment) {
        showLocalUnavailable(fragment != null ? fragment.getParentActivity() : null);
    }

    /**
     * impl3：SendMessagesHelper.sendMessage(SendMessageParams) 本地总闸分发。
     * 覆盖 audit-C §2.1 参数矩阵全部载荷，未识别载荷在 sendLocalMediaMessage
     * 兜底提示，绝不静默吞。
     */
    public void handleLocalSend(SendMessagesHelper.SendMessageParams params) {
        if (params == null) {
            return;
        }
        if (params.retryMessageObject != null) {
            retryLocalMessage(params.retryMessageObject);
            return;
        }
        if (isPlainTextMessage(params)) {
            if (params.webPage != null) {
                sendLocalMediaMessage(params);
            } else if (!trySendLocalDice(params)) {
                sendLocalTextMessage(params);
            }
            return;
        }
        sendLocalMediaMessage(params);
    }

    // impl3 §2.1：骰子/老虎机等 emoji 造 mediaDice 落盘，原生渲染动画与点数。
    // 点数上限按官方：🎰 1-64，🏀/⚽ 1-5，其余 1-6。
    private boolean trySendLocalDice(SendMessagesHelper.SendMessageParams params) {
        String text = params.message;
        if (text == null || text.length() >= 30 || params.scheduleDate != 0
                || (params.entities != null && !params.entities.isEmpty())) {
            return false;
        }
        HashSet<String> diceEmojies = MessagesController.getInstance(currentAccount).diceEmojies;
        if (diceEmojies == null || !diceEmojies.contains(text.replace("\ufe0f", ""))) {
            return false;
        }
        int max = 6;
        if (text.contains("\uD83C\uDFB0")) { // 🎰
            max = 64;
        } else if (text.contains("\uD83C\uDFC0") || text.contains("\u26BD")) { // 🏀 ⚽
            max = 5;
        }
        long dialogId = params.peer;
        TLRPC.TL_message message = new TLRPC.TL_message();
        fillMessageHeader(message, dialogId, getSpeaker(dialogId), nowSec());
        message.message = "";
        TLRPC.TL_messageMediaDice media = new TLRPC.TL_messageMediaDice();
        media.emoticon = text;
        media.value = 1 + (int) (Math.random() * max);
        message.media = media;
        message.flags |= 0x200; // FLAG_9 has media
        applyReply(message, params);
        putMessageWithAllocatedId(dialogId, message, isNormalMode());
        return true;
    }

    // impl3：投票 media 归一化。poll.id 为 0 时补本地 id（sendVote 靠它做 key）；
    // results 补空壳并按 answers 对齐 voters 行，flags 置 FLAG_1|FLAG_2。
    private void normalizePollMedia(TLRPC.TL_messageMediaPoll media) {
        if (media.poll == null) {
            return;
        }
        if (media.poll.id == 0) {
            media.poll.id = nextLocalDocumentId();
        }
        if (media.results == null) {
            media.results = new TLRPC.TL_pollResults();
        }
        if (media.results.results == null) {
            media.results.results = new ArrayList<>();
        }
        if (media.poll.answers != null) {
            for (TLRPC.PollAnswer answer : media.poll.answers) {
                if (answer != null && findPollVoters(media, answer.option) == null) {
                    TLRPC.TL_pollAnswerVoters voters = new TLRPC.TL_pollAnswerVoters();
                    voters.option = answer.option;
                    voters.voters = 0;
                    media.results.results.add(voters);
                }
            }
        }
        media.results.flags |= 2 | 4; // FLAG_1 results + FLAG_2 total_voters
    }

    private TLRPC.PollAnswerVoters findPollVoters(TLRPC.TL_messageMediaPoll media, byte[] option) {
        if (media == null || media.results == null || media.results.results == null || option == null) {
            return null;
        }
        for (TLRPC.PollAnswerVoters voters : media.results.results) {
            if (voters != null && java.util.Arrays.equals(voters.option, option)) {
                return voters;
            }
        }
        return null;
    }

    // impl3：TL_game.serialize 无条件写 photo/short_name/title/description，补非空。
    private void normalizeGame(TLRPC.TL_game game) {
        if (game.id == 0) {
            game.id = nextLocalDocumentId();
            game.access_hash = game.id;
        }
        if (game.short_name == null) {
            game.short_name = "";
        }
        if (game.title == null) {
            game.title = game.short_name;
        }
        if (game.description == null) {
            game.description = "";
        }
        if (game.photo == null) {
            game.photo = new TLRPC.TL_photoEmpty();
        }
        if (game.document == null) {
            game.flags &= ~1; // FLAG_0 document
        }
    }

    /** impl3 B-01：转发本地落盘。逐条深拷贝，正 id 分配，不造负 id 发送中。 */
    public void forwardLocalMessages(ArrayList<MessageObject> messages, long peer,
                                     boolean forwardFromMyName, boolean hideCaption,
                                     int scheduleDate, MessageObject replyToTopMsg) {
        if (messages == null || peer == 0) {
            return;
        }
        HashMap<Long, Long> groupedMap = new HashMap<>();
        for (MessageObject msgObj : messages) {
            if (msgObj == null || msgObj.messageOwner == null
                    || !(msgObj.messageOwner instanceof TLRPC.TL_message)) {
                continue;
            }
            TLRPC.Message src = msgObj.messageOwner;
            TLRPC.Message copy = TLObject.deepCopy(src, TLRPC.Message::TLdeserialize);
            if (copy == null) {
                continue;
            }
            // 深拷贝走 TL 序列化，custom 字段不随行，逐个重置/回填。
            copy.attachPath = src.attachPath != null ? src.attachPath : "";
            copy.params = null;
            copy.random_id = 0;
            copy.local_id = 0;
            copy.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
            copy.dialog_id = peer;
            copy.peer_id = peerForDialog(peer);
            copy.date = scheduleDate != 0 ? scheduleDate : nowSec();
            long fromUserId = getSpeaker(peer);
            TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
            from.user_id = fromUserId;
            copy.from_id = from;
            copy.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            copy.out = fromUserId == selfId();
            copy.unread = false;
            if (forwardFromMyName) {
                copy.fwd_from = null;
                copy.flags &= ~TLRPC.MESSAGE_FLAG_FWD;
            } else if (copy.fwd_from == null) {
                TLRPC.TL_messageFwdHeader header = new TLRPC.TL_messageFwdHeader();
                header.flags |= 1 | 4; // from_id + channel_post
                header.from_id = src.from_id != null ? src.from_id : src.peer_id;
                header.channel_post = src.id;
                header.date = src.date;
                copy.fwd_from = header;
                copy.flags |= TLRPC.MESSAGE_FLAG_FWD;
            }
            if (hideCaption && copy.media != null
                    && !(copy.media instanceof TLRPC.TL_messageMediaEmpty)) {
                copy.message = "";
                copy.entities = new ArrayList<>();
                copy.flags &= ~128; // FLAG_7 entities
            }
            if (copy.message == null) {
                copy.message = "";
            }
            if (replyToTopMsg != null) {
                TLRPC.TL_messageReplyHeader reply = new TLRPC.TL_messageReplyHeader();
                reply.flags |= 16;
                reply.reply_to_msg_id = replyToTopMsg.getId();
                copy.reply_to = reply;
                copy.flags |= 8; // FLAG_3 reply
            } else {
                copy.reply_to = null;
                copy.flags &= ~8;
            }
            // 转发副本不带原消息的反应/浏览/编辑标记。
            copy.reactions = null;
            copy.flags &= ~1048576; // FLAG_20 reactions
            copy.views = 0;
            copy.forwards = 0;
            copy.flags &= ~1024; // FLAG_10 views
            copy.edit_date = 0;
            copy.flags &= ~32768; // FLAG_15 edit_date
            if (copy.grouped_id != 0) {
                Long mapped = groupedMap.get(copy.grouped_id);
                if (mapped == null) {
                    mapped = nextLocalDocumentId();
                    groupedMap.put(copy.grouped_id, mapped);
                }
                copy.grouped_id = mapped;
                copy.flags |= 131072; // FLAG_17 grouped
            }
            if (copy.media instanceof TLRPC.TL_messageMediaPoll) {
                normalizePollMedia((TLRPC.TL_messageMediaPoll) copy.media);
            }
            // round2-c：转发 document 时 attachPath 失效/为空则按注册表或
            // 落盘副本恢复，避免转发出去的贴纸/图片空白。
            if (copy.media instanceof TLRPC.TL_messageMediaDocument
                    && ((TLRPC.TL_messageMediaDocument) copy.media).document
                    instanceof TLRPC.TL_document) {
                TLRPC.TL_document copyDocument = (TLRPC.TL_document)
                        ((TLRPC.TL_messageMediaDocument) copy.media).document;
                if (copy.attachPath == null || copy.attachPath.length() == 0
                        || !new File(copy.attachPath).exists()) {
                    copy.attachPath = normalizeLocalDocument(copyDocument, copy.attachPath);
                }
            }
            putMessageWithAllocatedId(peer, copy, isNormalMode());
        }
    }

    // impl3：已落盘消息原地更新的统一收尾（编辑/投票/待办/反应共用）。
    private void persistMessageObject(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }
        ArrayList<TLRPC.Message> messages = new ArrayList<>();
        messages.add(messageObject.messageOwner);
        MessagesStorage.getInstance(currentAccount).putMessages(messages, true, false, false, 0,
                messageObject.scheduled ? 1 : 0, 0);
        ArrayList<MessageObject> objects = new ArrayList<>();
        objects.add(messageObject);
        NotificationCenter.getInstance(currentAccount).postNotificationName(
                NotificationCenter.replaceMessagesObjects, messageObject.getDialogId(), objects);
        refreshDialogPreview(messageObject.getDialogId());
    }

    private void finishLocalEdit(MessageObject messageObject) {
        TLRPC.Message message = messageObject.messageOwner;
        message.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
        message.edit_date = nowSec();
        message.flags |= 32768; // FLAG_15 edit_date
        if (message.params != null) {
            message.params.remove("prevMedia");
        }
        messageObject.caption = null;
        messageObject.type = -1;
        messageObject.setType();
        persistMessageObject(messageObject);
    }

    /**
     * impl3 B-02：原生媒体编辑本地落盘（换图/换文件/投票加选项/改 caption）。
     * 原生链乐观改内存后等上传+editMessage 回调清 EDITING 态，本地直接定稿。
     */
    public void editLocalMessageNative(MessageObject messageObject,
                                       TLRPC.TL_inputPollAnswer pollToAddOption,
                                       TLRPC.TL_photo photo, TLRPC.TL_document document,
                                       String path, boolean hasMediaSpoilers) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }
        TLRPC.Message message = messageObject.messageOwner;
        if (pollToAddOption != null && message.media instanceof TLRPC.TL_messageMediaPoll) {
            TLRPC.TL_messageMediaPoll media = (TLRPC.TL_messageMediaPoll) message.media;
            TLRPC.TL_pollAnswer answer = new TLRPC.TL_pollAnswer();
            if (pollToAddOption.text != null) {
                answer.text = pollToAddOption.text;
            }
            answer.option = pollToAddOption.option != null ? pollToAddOption.option : new byte[0];
            if (photo != null) {
                TLRPC.TL_messageMediaPhoto answerMedia = new TLRPC.TL_messageMediaPhoto();
                answerMedia.flags |= 3;
                answerMedia.photo = photo;
                answerMedia.spoiler = hasMediaSpoilers;
                answer.media = answerMedia;
                if (path != null && path.length() > 0) {
                    message.attachPath = path;
                }
            } else if (document != null) {
                TLRPC.TL_messageMediaDocument answerMedia = new TLRPC.TL_messageMediaDocument();
                answerMedia.flags |= 3;
                answerMedia.document = document;
                answerMedia.spoiler = hasMediaSpoilers;
                answer.media = answerMedia;
                if (path != null && path.length() > 0) {
                    message.attachPath = path;
                }
            }
            if (media.poll.answers == null) {
                media.poll.answers = new ArrayList<>();
            }
            media.poll.answers.add(answer);
            normalizePollMedia(media);
        } else if (photo != null) {
            TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
            media.flags |= 3;
            media.photo = photo;
            media.spoiler = hasMediaSpoilers;
            message.media = media;
            message.flags |= 0x200;
            if (path != null && path.length() > 0) {
                message.attachPath = path;
            } else if (photo.sizes != null && !photo.sizes.isEmpty()) {
                TLRPC.FileLocation location = photo.sizes.get(photo.sizes.size() - 1).location;
                if (location != null) {
                    message.attachPath = FileLoader.getInstance(currentAccount)
                            .getPathToAttach(location, true).toString();
                }
            }
        } else if (document != null) {
            TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
            media.flags |= 3;
            media.document = document;
            media.spoiler = hasMediaSpoilers;
            message.media = media;
            message.flags |= 0x200;
            // round2-c：编辑换文件与发送同口径归一化落盘。
            message.attachPath = normalizeLocalDocument(document, path);
        }
        if (messageObject.editingMessage != null) {
            message.message = messageObject.editingMessage.toString();
            message.entities = messageObject.editingMessageEntities;
            applyEntities(message, messageObject.getDialogId());
        }
        finishLocalEdit(messageObject);
    }

    /** impl3 B-02：原生文本编辑本地落盘（含定时改期，口径同发送）。 */
    public void editLocalMessageTextNative(MessageObject messageObject, String newText,
                                           ArrayList<TLRPC.MessageEntity> entities,
                                           int scheduleDate) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }
        TLRPC.Message message = messageObject.messageOwner;
        if (newText != null) {
            message.message = newText;
        }
        if (entities != null) {
            message.entities = entities;
        }
        applyEntities(message, messageObject.getDialogId());
        if (scheduleDate != 0) {
            message.date = scheduleDate;
        }
        finishLocalEdit(messageObject);
    }

    /** impl3 B-02：富文本编辑本地落盘，不置 EDITING 态等回调。 */
    public void editLocalRichMessage(MessageObject messageObject, Object richMessage) {
        if (messageObject == null || messageObject.messageOwner == null || richMessage == null) {
            return;
        }
        messageObject.messageOwner.rich_message = (org.telegram.tgnet.tl.TL_iv.RichMessage) richMessage;
        messageObject.messageOwner.flags2 |= 8192; // flags2 FLAG_13 rich_message
        finishLocalEdit(messageObject);
    }

    /** impl3：删除投票选项本地落盘。 */
    public void deleteLocalPollOption(MessageObject messageObject, byte[] option) {
        if (messageObject == null || messageObject.messageOwner == null || option == null
                || !(messageObject.messageOwner.media instanceof TLRPC.TL_messageMediaPoll)) {
            return;
        }
        TLRPC.TL_messageMediaPoll media = (TLRPC.TL_messageMediaPoll) messageObject.messageOwner.media;
        if (media.poll != null && media.poll.answers != null) {
            for (int i = media.poll.answers.size() - 1; i >= 0; i--) {
                TLRPC.PollAnswer answer = media.poll.answers.get(i);
                if (answer != null && java.util.Arrays.equals(answer.option, option)) {
                    media.poll.answers.remove(i);
                }
            }
        }
        if (media.results != null && media.results.results != null) {
            for (int i = media.results.results.size() - 1; i >= 0; i--) {
                TLRPC.PollAnswerVoters voters = media.results.results.get(i);
                if (voters != null && java.util.Arrays.equals(voters.option, option)) {
                    media.results.results.remove(i);
                }
            }
        }
        finishLocalEdit(messageObject);
    }

    /** impl3：投票本地落盘（chosen + 计数 + total_voters），不清 waiting 表——根本不入表。 */
    public void voteLocal(MessageObject messageObject, ArrayList<TLRPC.PollAnswer> answers) {
        if (messageObject == null || messageObject.messageOwner == null
                || !(messageObject.messageOwner.media instanceof TLRPC.TL_messageMediaPoll)) {
            return;
        }
        TLRPC.TL_messageMediaPoll media = (TLRPC.TL_messageMediaPoll) messageObject.messageOwner.media;
        normalizePollMedia(media);
        HashSet<String> chosenKeys = new HashSet<>();
        if (answers != null) {
            for (TLRPC.PollAnswer answer : answers) {
                if (answer != null && answer.option != null) {
                    chosenKeys.add(java.util.Arrays.toString(answer.option));
                }
            }
        }
        boolean wasVoted = false;
        boolean nowVoted = !chosenKeys.isEmpty();
        for (TLRPC.PollAnswerVoters voters : media.results.results) {
            boolean wasChosen = voters.chosen;
            boolean nowChosen = chosenKeys.contains(java.util.Arrays.toString(voters.option));
            if (wasChosen) {
                wasVoted = true;
            }
            if (nowChosen && !wasChosen) {
                voters.voters++;
            } else if (!nowChosen && wasChosen) {
                voters.voters = Math.max(0, voters.voters - 1);
            }
            voters.chosen = nowChosen;
            voters.flags = nowChosen ? (voters.flags | 1) : (voters.flags & ~1);
        }
        if (nowVoted && !wasVoted) {
            media.results.total_voters++;
        } else if (!nowVoted && wasVoted) {
            media.results.total_voters = Math.max(0, media.results.total_voters - 1);
        }
        persistMessageObject(messageObject);
    }

    /** impl3：待办勾选本地落盘（内存与库同改，不走 storage.toggleTodo 防双翻）。 */
    public void toggleTodoLocal(long sendAs, MessageObject messageObject,
                                TLRPC.TodoItem task, boolean enabled) {
        if (messageObject == null || messageObject.messageOwner == null || task == null
                || !(messageObject.messageOwner.media instanceof TLRPC.TL_messageMediaToDo)) {
            return;
        }
        TLRPC.TL_messageMediaToDo media = (TLRPC.TL_messageMediaToDo) messageObject.messageOwner.media;
        if (media.completions == null) {
            media.completions = new ArrayList<>();
        }
        long by = sendAs != 0 ? sendAs : getSpeaker(messageObject.getDialogId());
        MessageObject.toggleTodo(currentAccount, by, media, task.id, enabled, nowSec());
        persistMessageObject(messageObject);
    }

    /** impl3 B-04：表情回应本地落盘（计数 + chosen），重启不丢。 */
    public void applyLocalReactions(MessageObject messageObject,
                                    ArrayList<TLRPC.Reaction> reactions) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }
        TLRPC.Message message = messageObject.messageOwner;
        if (message.reactions == null) {
            message.reactions = new TLRPC.TL_messageReactions();
        }
        if (message.reactions.results == null) {
            message.reactions.results = new ArrayList<>();
        }
        ArrayList<TLRPC.ReactionCount> results = message.reactions.results;
        for (TLRPC.ReactionCount count : results) {
            if (count.chosen && !containsReaction(reactions, count.reaction)) {
                count.count = Math.max(0, count.count - 1);
                count.chosen = false;
                count.flags &= ~1;
            }
        }
        if (reactions != null) {
            for (TLRPC.Reaction reaction : reactions) {
                TLRPC.ReactionCount found = null;
                for (TLRPC.ReactionCount count : results) {
                    if (reactionsEqual(count.reaction, reaction)) {
                        found = count;
                        break;
                    }
                }
                if (found == null) {
                    found = new TLRPC.TL_reactionCount();
                    found.reaction = reaction;
                    found.count = 0;
                    results.add(found);
                }
                if (!found.chosen) {
                    found.count++;
                    found.chosen = true;
                    found.flags |= 1;
                    found.chosen_order = 0;
                }
            }
        }
        for (int i = results.size() - 1; i >= 0; i--) {
            if (results.get(i).count <= 0) {
                results.remove(i);
            }
        }
        if (results.isEmpty()) {
            message.reactions = null;
            message.flags &= ~1048576; // FLAG_20 reactions
        } else {
            message.flags |= 1048576;
        }
        persistMessageObject(messageObject);
    }

    private boolean containsReaction(ArrayList<TLRPC.Reaction> reactions, TLRPC.Reaction target) {
        if (reactions == null) {
            return false;
        }
        for (TLRPC.Reaction reaction : reactions) {
            if (reactionsEqual(reaction, target)) {
                return true;
            }
        }
        return false;
    }

    private boolean reactionsEqual(TLRPC.Reaction a, TLRPC.Reaction b) {
        if (a == null || b == null) {
            return false;
        }
        if (a instanceof TLRPC.TL_reactionEmoji && b instanceof TLRPC.TL_reactionEmoji) {
            String ea = ((TLRPC.TL_reactionEmoji) a).emoticon;
            String eb = ((TLRPC.TL_reactionEmoji) b).emoticon;
            return ea != null && ea.equals(eb);
        }
        if (a instanceof TLRPC.TL_reactionCustomEmoji && b instanceof TLRPC.TL_reactionCustomEmoji) {
            return ((TLRPC.TL_reactionCustomEmoji) a).document_id
                    == ((TLRPC.TL_reactionCustomEmoji) b).document_id;
        }
        return false;
    }

    /**
     * impl3 §2.4：失败/卡住消息重发本地处理。
     * 正 id 失败条原地重置：调试双勾、正常模式重新 6.5 秒失败；
     * 负 id 卡住条（旧转发/截图造的）深拷贝转正 id 落盘并删旧行，
     * 冷启动 unsent 重放走同一路，不再卡死。
     */
    public boolean retryLocalMessage(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return false;
        }
        TLRPC.Message message = messageObject.messageOwner;
        long dialogId = messageObject.getDialogId();
        if (message.action instanceof TLRPC.TL_messageActionGramTransfer
                || message.action instanceof TLRPC.TL_messageEncryptedAction) {
            return false;
        }
        if (messageObject.isEditing() || message.send_state == MessageObject.MESSAGE_SEND_STATE_EDITING) {
            editLocalMessageNative(messageObject, null, null, null, null, false);
            return true;
        }
        if (message.id >= 0) {
            if (isNormalMode()) {
                message.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING;
                message.unread = true;
                persistMessageObject(messageObject);
                scheduleBannedFail(message);
            } else {
                message.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
                persistMessageObject(messageObject);
                if (message.out) {
                    pushOutbox(dialogId, message.id);
                }
            }
            return true;
        }
        TLRPC.Message copy = TLObject.deepCopy(message, TLRPC.Message::TLdeserialize);
        if (copy == null) {
            return false;
        }
        copy.attachPath = message.attachPath != null ? message.attachPath : "";
        copy.params = null;
        copy.random_id = 0;
        copy.local_id = 0;
        copy.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
        copy.dialog_id = dialogId;
        copy.date = nowSec();
        int oldId = message.id;
        ArrayList<Integer> deleteIds = new ArrayList<>();
        deleteIds.add(oldId);
        MessagesStorage.getInstance(currentAccount)
                .markMessagesAsDeleted(dialogId, deleteIds, false, false, 0, 0);
        NotificationCenter.getInstance(currentAccount).postNotificationName(
                NotificationCenter.messagesDeleted, deleteIds, 0L, false);
        putMessageWithAllocatedId(dialogId, copy, isNormalMode());
        return true;
    }

    /** impl3：截图通知本地落盘（正 id 服务消息，不卡发送中）。 */
    public void addLocalScreenshotMessage(long dialogId, int replyToMsgId) {
        TLRPC.TL_messageService message = new TLRPC.TL_messageService();
        fillMessageHeader(message, dialogId, selfId(), nowSec());
        message.action = new TLRPC.TL_messageActionScreenshotTaken();
        if (replyToMsgId != 0) {
            TLRPC.TL_messageReplyHeader reply = new TLRPC.TL_messageReplyHeader();
            reply.flags |= 16;
            reply.reply_to_msg_id = replyToMsgId;
            message.reply_to = reply;
            message.flags |= 8;
        }
        putMessageWithAllocatedId(dialogId, message);
    }

    /** impl3：sendGame 本地落盘（inputMediaGame 只有 id/short_name，补静态卡）。 */
    public void sendLocalGameMessage(long dialogId, TLRPC.TL_inputMediaGame inputGame) {
        if (dialogId == 0 || inputGame == null) {
            return;
        }
        TLRPC.TL_game game = new TLRPC.TL_game();
        if (inputGame.id instanceof TLRPC.TL_inputGameShortName) {
            game.short_name = ((TLRPC.TL_inputGameShortName) inputGame.id).short_name;
        } else if (inputGame.id instanceof TLRPC.TL_inputGameID) {
            game.id = ((TLRPC.TL_inputGameID) inputGame.id).id;
            game.access_hash = ((TLRPC.TL_inputGameID) inputGame.id).access_hash;
        }
        normalizeGame(game);
        TLRPC.TL_message message = new TLRPC.TL_message();
        fillMessageHeader(message, dialogId, getSpeaker(dialogId), nowSec());
        message.message = "";
        TLRPC.TL_messageMediaGame media = new TLRPC.TL_messageMediaGame();
        media.game = game;
        message.media = media;
        message.flags |= 0x200;
        putMessageWithAllocatedId(dialogId, message, isNormalMode());
    }

    // ------------------------------------------------------------------
    // §3.3 本地模式的显式重置入口（不经 UserConfig.clearConfig，该路径已被
    // 守卫封死）。清库走 MessagesStorage 的既有清库通道。
    // ------------------------------------------------------------------
    public void resetLocalData() {
        // 未决项 R-3：设计文档 §3.3 只定「走 storage 清库、不经 clearConfig」，
        // 未给确切清库方法名，本期不实现，避免误清。
    }
}
