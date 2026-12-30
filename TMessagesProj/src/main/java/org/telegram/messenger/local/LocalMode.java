package org.telegram.messenger.local;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;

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
    private long selfId() {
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
        // phase1：仅在首次种号时铺示例数据（联系人 + 私聊 + 群聊），
        // 让冷启动主界面有内容可看；老用户升级不重复铺、不动已有数据。
        getInstance(account).seedExamples();
    }

    // phase1 种子示例：3 个联系人（小红带会员星标）、2 个有消息的私聊、
    // 1 个演示群。全部走与 UI 相同的造人/建群/发消息入口，落盘与内存
    // 同步口径一致；失败不许影响进主界面。
    private void seedExamples() {
        try {
            int now = nowSec();
            long xiaoming = addLocalContact("小明", false, 0);
            long xiaohong = addLocalContact("小红", true, 0);
            long aqiang = addLocalContact("阿强", false, 0);
            addLocalMessage(xiaoming, xiaoming, "你好，这是本地演示消息", now - 3600, null);
            addLocalMessage(xiaoming, selfId(), "收到，本地模式运行正常", now - 3540, null);
            addLocalMessage(xiaohong, xiaohong, "离线也能聊天，飞行模式可用", now - 1800, null);
            ArrayList<Long> members = new ArrayList<>();
            members.add(xiaoming);
            members.add(xiaohong);
            members.add(aqiang);
            long groupId = createLocalGroup("演示群聊", members);
            addLocalMessage(-groupId, xiaoming, "大家好，这是本地群聊", now, null);
        } catch (Exception e) {
            // 种子示例只是演示内容，失败保持空列表即可。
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
        participants.participants.add(newParticipant(selfId, selfId, date));
        for (Long memberId : memberIds) {
            if (memberId == selfId) {
                continue;
            }
            participants.participants.add(newParticipant(memberId, selfId, date));
        }
        chatFull.participants = participants;
        chatFull.notify_settings = new TLRPC.TL_peerNotifySettings();
        // updateChatInfo(ChatFull, boolean) 已核实（MessagesStorage.java L7766）。
        MessagesStorage.getInstance(currentAccount).updateChatInfo(chatFull, false);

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
        allocateMessageId(dialogId, mid -> {
            message.id = mid;
            // putMessages 七参重载已核实（MessagesStorage.java L13686）：
            // (ArrayList<Message>, withTransaction, useQueue, doNotUpdateDialogDate,
            //  downloadMask, mode, threadMessageId)；实参取官方同类调用范式
            // （MessagesController.java L17075：true, false, false, mask, 0, 0）。
            ArrayList<TLRPC.Message> messages = new ArrayList<>();
            messages.add(message);
            MessagesStorage.getInstance(currentAccount).putMessages(messages, true, false, false, 0, 0, 0);
            // MessageObject 四参构造已由官方调用点核实存在
            // （SendMessagesHelper.java L1895、MessagesController.java L10470）。
            MessageObject messageObject = new MessageObject(currentAccount, message, false, false);
            ArrayList<MessageObject> arrayList = new ArrayList<>();
            arrayList.add(messageObject);
            // 官方共用界面刷新入口（MessagesController.java L22223），不要自己拼通知。
            MessagesController.getInstance(currentAccount).updateInterfaceWithMessages(dialogId, arrayList, 0);
        });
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
        message.message = text;
        if (entities != null) {
            message.entities = entities;
        }
        putMessageWithAllocatedId(dialogId, message);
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
        addLocalMessage(dialogId, fromUserId, params.message, date, params.entities);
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
            TLRPC.User user = UserConfig.getInstance(currentAccount).getCurrentUser();
            if (user == null) {
                return false;
            }
            if (name != null && name.trim().length() > 0) {
                user.first_name = name.trim();
            }
            user.premium = premium;
            fixUserFlags(user);
            MessagesController.getInstance(currentAccount).putUser(user, false);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(user);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, new ArrayList<>(), true, false);
            UserConfig.getInstance(currentAccount).saveConfig(false);
            return true;
        } catch (Exception e) {
            return false;
        }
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
