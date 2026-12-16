package io.mrarm.irc.chat;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.appcompat.view.ActionMode;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.floatingactionbutton.FloatingActionButton;

import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import io.mrarm.chatlib.ChannelInfoListener;
import io.mrarm.chatlib.ResponseCallback;
import io.mrarm.chatlib.StatusMessageListener;
import io.mrarm.chatlib.dto.ChannelInfo;
import io.mrarm.chatlib.dto.MessageFilterOptions;
import io.mrarm.chatlib.dto.MessageId;
import io.mrarm.chatlib.dto.MessageInfo;
import io.mrarm.chatlib.dto.MessageList;
import io.mrarm.chatlib.dto.MessageListAfterIdentifier;
import io.mrarm.chatlib.dto.MessageSenderInfo;
import io.mrarm.chatlib.dto.NickWithPrefix;
import io.mrarm.chatlib.dto.StatusMessageInfo;
import io.mrarm.chatlib.dto.StatusMessageList;
import io.mrarm.chatlib.irc.ServerConnectionApi;
import io.mrarm.chatlib.message.MessageListener;
import io.mrarm.chatlib.message.MessageStorageApi;
import io.mrarm.irc.ChannelNotificationManager;
import io.mrarm.irc.IRCChooserTargetService;
import io.mrarm.irc.MainActivity;
import io.mrarm.irc.NotificationManager;
import io.mrarm.irc.R;
import io.mrarm.irc.ServerConnectionInfo;
import io.mrarm.irc.ServerConnectionManager;
import io.mrarm.irc.config.AppSettings;
import io.mrarm.irc.config.ChatSettings;
import io.mrarm.irc.config.MessageFormatSettings;
import io.mrarm.irc.config.UiSettingChangeCallback;
import io.mrarm.irc.util.IRCUtils;
import io.mrarm.irc.util.LongPressSelectTouchListener;
import io.mrarm.irc.util.ScrollPosLinearLayoutManager;
import io.mrarm.irc.config.SettingsHelper;


public class ChatMessagesFragment extends Fragment implements StatusMessageListener,
        MessageListener, ChannelInfoListener, NotificationManager.UnreadMessageCountCallback,
        ServerConnectionInfo.StorageChangeListener {

    private static final String TAG = "ChatMessagesFragment";

    private static final String ARG_SERVER_UUID = "server_uuid";
    private static final String ARG_DISPLAY_STATUS = "display_status";
    private static final String ARG_CHANNEL_NAME = "channel";

    private static final int LOAD_MORE_BEFORE_INDEX = 10;

    private static final MessageFilterOptions sFilterJoinParts;

    private List<NickWithPrefix> mMembers = null;

    private ServerConnectionInfo mConnection;
    private String mChannelName;
    private MessageStorageApi mLastStorageApi;
    private String mChannelTopic;
    private MessageSenderInfo mChannelTopicSetBy;
    private Date mChannelTopicSetOn;
    private RecyclerView mRecyclerView;
    public static final String PREF_FAB_TRANSLATION_X = "chat_scroll_to_bottom_fab_x";
    public static final String PREF_FAB_TRANSLATION_Y = "chat_scroll_to_bottom_fab_y";
    private static final float FAB_SCALE_FACTOR = 1.3f;

    private ScrollPosLinearLayoutManager mLayoutManager;
    private ChatMessagesAdapter mAdapter;
    private ServerStatusMessagesAdapter mStatusAdapter;
    private List<StatusMessageInfo> mStatusMessages;
    private boolean mNeedsUnsubscribeChannelInfo = false;
    private boolean mNeedsUnsubscribeMessages = false;
    private boolean mNeedsUnsubscribeStatusMessages = false;
    private MessageListAfterIdentifier mLoadOlderIdentifier;
    private MessageListAfterIdentifier mLoadNewerIdentifier;
    private boolean mIsLoadingMore;
    private MessageFilterOptions mMessageFilterOptions;
    private View mUnreadCtr;
    private TextView mUnreadText;
    private View mUnreadDiscard;
    private FloatingActionButton mScrollToBottomFab;
    private boolean mIsFabDragging = false;
    private long mUnreadCheckedFirst = -1;
    private long mUnreadCheckedLast = -1;
    private MessageId mUnreadCheckFor;

    static {
        sFilterJoinParts = new MessageFilterOptions();
        sFilterJoinParts.excludeMessageTypes = new ArrayList<>();
        sFilterJoinParts.excludeMessageTypes.add(MessageInfo.MessageType.JOIN);
        sFilterJoinParts.excludeMessageTypes.add(MessageInfo.MessageType.PART);
        sFilterJoinParts.excludeMessageTypes.add(MessageInfo.MessageType.QUIT);
    }

    public ChatMessagesFragment() {
    }

    @Override
    public void setUserVisibleHint(boolean isVisibleToUser) {
        super.setUserVisibleHint(isVisibleToUser);
        if (isVisibleToUser && getParentFragment() != null)
            updateParentCurrentChannel();
        if (isVisibleToUser && getParentFragment() != null)
            ((ChatFragment) getParentFragment()).getSendMessageHelper()
                    .setCurrentChannel(mChannelName);
        if (!isVisibleToUser) {
            hideMessagesActionMenu();
        }
        if (mConnection != null && mChannelName != null) {
            mConnection.getNotificationManager().getChannelManager(mChannelName, true).setOpened(getContext(), isVisibleToUser);

            if (isVisibleToUser) {
                updateUnreadCounter();
                mConnection.getNotificationManager().addUnreadMessageCountCallback(this);
            } else {
                mConnection.getNotificationManager().removeUnreadMessageCountCallback(this);
            }
        }
        if (mConnection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (isVisibleToUser)
                IRCChooserTargetService.setChannel(mConnection.getUUID(), mChannelName);
            else
                IRCChooserTargetService.unsetChannel(mConnection.getUUID(), mChannelName);
        }
    }

    public static ChatMessagesFragment newInstance(ServerConnectionInfo server,
                                                   String channelName) {
        ChatMessagesFragment fragment = new ChatMessagesFragment();
        Bundle args = new Bundle();
        args.putString(ARG_SERVER_UUID, server.getUUID().toString());
        if (channelName != null)
            args.putString(ARG_CHANNEL_NAME, channelName);
        fragment.setArguments(args);
        return fragment;
    }

    public static ChatMessagesFragment newStatusInstance(ServerConnectionInfo server) {
        ChatMessagesFragment fragment = new ChatMessagesFragment();
        Bundle args = new Bundle();
        args.putString(ARG_SERVER_UUID, server.getUUID().toString());
        args.putBoolean(ARG_DISPLAY_STATUS, true);
        fragment.setArguments(args);
        return fragment;
    }

    private MessageFilterOptions getFilterOptions() {
        return mMessageFilterOptions;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        UUID connectionUUID = UUID.fromString(requireArguments().getString(ARG_SERVER_UUID));
        ServerConnectionInfo connectionInfo = ServerConnectionManager.getInstance(requireContext())
                .getConnection(connectionUUID);
        mConnection = connectionInfo;
        mChannelName = requireArguments().getString(ARG_CHANNEL_NAME);

        if (mChannelName != null) {
            mAdapter = new ChatMessagesAdapter(this, new ArrayList<>(), new ArrayList<>());
            mAdapter.setMessageFont(ChatSettings.getFont(), ChatSettings.getFontSize());

            Log.i(TAG, "Request message list for: " + mChannelName);
            connectionInfo.getApiInstance().getChannelInfo(mChannelName,
                    (ChannelInfo channelInfo) -> {
                        Log.i(TAG, "Got channel info " + mChannelName);
                        mChannelTopic = channelInfo.getTopic();
                        mChannelTopicSetBy = channelInfo.getTopicSetBy();
                        mChannelTopicSetOn = channelInfo.getTopicSetOn();
                        onMemberListChanged(channelInfo.getMembers());
                    }, null);

            connectionInfo.getApiInstance().subscribeChannelInfo(mChannelName, this, null, null);
            mNeedsUnsubscribeChannelInfo = true;

            String msgIdStr = ((ChatFragment) requireParentFragment()).getAndClearMessageJump(mChannelName);
            MessageId msgId = null;
            if (msgIdStr != null)
                msgId = mConnection.getApiInstance().getMessageStorageApi().getMessageIdParser().parse(msgIdStr);
            reloadMessages(msgId);
        } else if (requireArguments().getBoolean(ARG_DISPLAY_STATUS)) {
            mStatusAdapter = new ServerStatusMessagesAdapter(mConnection, new StatusMessageList(new ArrayList<>()));
            mStatusAdapter.setMessageFont(ChatSettings.getFont(), ChatSettings.getFontSize());

            Log.i(TAG, "Request status message list");
            connectionInfo.getApiInstance().getStatusMessages(100, null,
                    (StatusMessageList messages) -> {
                        Log.i(TAG, "Got server status message list: " +
                                messages.getMessages().size() + " messages");
                        mStatusMessages = messages.getMessages();
                        mNeedsUnsubscribeStatusMessages = true;
                        updateMessageList(() -> {
                            mStatusAdapter.setMessages(messages);
                            if (mRecyclerView != null)
                                mRecyclerView.scrollToPosition(mStatusAdapter.getItemCount() - 1);
                        });

                        connectionInfo.getApiInstance().subscribeStatusMessages(ChatMessagesFragment.this, null, null);
                    }, null);
        }

        SettingsHelper.registerCallbacks(this);
        connectionInfo.addStorageChangeListener(this);
    }

    @Override
    public void onStorageApiChanged(ServerConnectionInfo connection) {
        if (mNeedsUnsubscribeMessages && getArguments() != null && mChannelName != null && mLastStorageApi != null) {
            try {
                mLastStorageApi.unsubscribeChannelMessages(mChannelName, ChatMessagesFragment.this, null, null);
            } catch (Exception ignored) {}
            mNeedsUnsubscribeMessages = false;
        }
        if (mChannelName != null && connection != null && connection.getApiInstance() != null) {
            mNeedsUnsubscribeMessages = false;
            reloadMessages(null);
        } else if (mAdapter != null) {
            mAdapter.setMessages(new java.util.ArrayList<>(), new java.util.ArrayList<>());
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();

        SettingsHelper.unregisterCallbacks(this);
        if (mConnection != null) {
            mConnection.removeStorageChangeListener(this);
        }

        if (mNeedsUnsubscribeChannelInfo && getArguments() != null && mConnection != null && mConnection.getApiInstance() != null)
            mConnection.getApiInstance().unsubscribeChannelInfo(getArguments().getString(ARG_CHANNEL_NAME), ChatMessagesFragment.this, null, null);
        if (mNeedsUnsubscribeMessages && getArguments() != null && mLastStorageApi != null)
            mLastStorageApi.unsubscribeChannelMessages(getArguments().getString(ARG_CHANNEL_NAME), ChatMessagesFragment.this, null, null);
        if (mNeedsUnsubscribeStatusMessages && mConnection != null && mConnection.getApiInstance() != null)
            mConnection.getApiInstance().unsubscribeStatusMessages(ChatMessagesFragment.this, null, null);

        if (mConnection != null && mConnection.getNotificationManager() != null)
            mConnection.getNotificationManager().removeUnreadMessageCountCallback(this);

        hideMessagesActionMenu();
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container,
                             Bundle savedInstanceState) {

        View rootView = inflater.inflate(R.layout.chat_messages_fragment, container, false);
        synchronized (this) {
            mRecyclerView = rootView.findViewById(R.id.messages);
            mUnreadCtr = rootView.findViewById(R.id.unread_counter_ctr);
            mUnreadText = rootView.findViewById(R.id.unread_counter);
            mUnreadDiscard = rootView.findViewById(R.id.unread_counter_discard);
            mScrollToBottomFab = rootView.findViewById(R.id.scroll_to_bottom);
        }
        if (mScrollToBottomFab != null) {
            applySavedFabPosition();

            mScrollToBottomFab.setOnLongClickListener((v) -> {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                mIsFabDragging = true;
                if (v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                }
                Toast.makeText(getContext(), R.string.fab_drag_hint, Toast.LENGTH_SHORT).show();
                return true;
            });

            mScrollToBottomFab.setOnTouchListener(new View.OnTouchListener() {
                private float lastRawX, lastRawY;
                private float startTransX, startTransY;

                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    switch (event.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            lastRawX = event.getRawX();
                            lastRawY = event.getRawY();
                            startTransX = v.getTranslationX();
                            startTransY = v.getTranslationY();
                            break;

                        case MotionEvent.ACTION_MOVE:
                            if (mIsFabDragging) {
                                float dx = event.getRawX() - lastRawX;
                                float dy = event.getRawY() - lastRawY;
                                float newTransX = v.getTranslationX() + dx;
                                float newTransY = v.getTranslationY() + dy;

                                View parent = (View) v.getParent();
                                if (parent != null && parent.getWidth() > 0 && parent.getHeight() > 0) {
                                    float parentWidth = parent.getWidth();
                                    float parentHeight = parent.getHeight();
                                    float scaleX = v.getScaleX();
                                    float scaleY = v.getScaleY();
                                    float scaledHalfW = (v.getWidth() * scaleX) / 2f;
                                    float scaledHalfH = (v.getHeight() * scaleY) / 2f;
                                    float unscaledW = v.getWidth();
                                    float unscaledH = v.getHeight();
                                    float margin = 16f * v.getResources().getDisplayMetrics().density;

                                    float minTransX = -(parentWidth - 2 * margin - (unscaledW / 2f + scaledHalfW));
                                    float maxTransX = 0f;
                                    float minTransY = -(parentHeight - 2 * margin - (unscaledH / 2f + scaledHalfH));
                                    float maxTransY = 0f;

                                    if (minTransX > maxTransX) minTransX = maxTransX;
                                    if (minTransY > maxTransY) minTransY = maxTransY;

                                    newTransX = Math.max(minTransX, Math.min(maxTransX, newTransX));
                                    newTransY = Math.max(minTransY, Math.min(maxTransY, newTransY));
                                }

                                v.setTranslationX(newTransX);
                                v.setTranslationY(newTransY);
                                lastRawX = event.getRawX();
                                lastRawY = event.getRawY();
                                return true;
                            } else {
                                lastRawX = event.getRawX();
                                lastRawY = event.getRawY();
                            }
                            break;

                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            if (mIsFabDragging) {
                                mIsFabDragging = false;
                                saveFabPosition(v.getTranslationX(), v.getTranslationY());
                                float totalMove = Math.abs(v.getTranslationX() - startTransX) + Math.abs(v.getTranslationY() - startTransY);
                                float threshold = 10f * v.getResources().getDisplayMetrics().density;
                                if (totalMove < threshold) {
                                    showFabResetDialog();
                                }
                                return true;
                            }
                            break;
                    }
                    return mIsFabDragging;
                }
            });

            mScrollToBottomFab.setOnClickListener((v) -> jumpToBottom());
        }
        mLayoutManager = new ScrollPosLinearLayoutManager(getContext());
        mLayoutManager.setStackFromEnd(true);
        mRecyclerView.setLayoutManager(mLayoutManager);

        mRecyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                updateScrollToBottomButtonVisibility();
                if (mAdapter == null)
                    return;
                checkForUnreadMessages();
                int firstVisible = mLayoutManager.findFirstVisibleItemPosition();
                if (firstVisible >= 0 && firstVisible < LOAD_MORE_BEFORE_INDEX) {
                    if (mIsLoadingMore || mLoadOlderIdentifier == null || !mAdapter.hasMessages())
                        return;
                    Log.i(TAG, "Load more (older): " + mChannelName);
                    mIsLoadingMore = true;
                    mConnection.getApiInstance().getMessageStorageApi().getMessages(mChannelName,
                            100, getFilterOptions(), mLoadOlderIdentifier,
                            (MessageList messages) -> {
                                updateMessageList(() -> {
                                    mAdapter.addMessagesToTop(messages.getMessages(),
                                            messages.getMessageIds());
                                    mLoadOlderIdentifier = messages.getOlder();
                                    mIsLoadingMore = false;
                                });
                            }, null);
                }
                int lastVisible = mLayoutManager.findLastVisibleItemPosition();
                if (lastVisible <= mAdapter.getItemCount() &&
                        lastVisible > mAdapter.getItemCount() - LOAD_MORE_BEFORE_INDEX) {
                    if (mIsLoadingMore || mLoadNewerIdentifier == null || !mAdapter.hasMessages())
                        return;
                    Log.i(TAG, "Load more (newer): " + mChannelName);
                    mIsLoadingMore = true;
                    mConnection.getApiInstance().getMessageStorageApi().getMessages(mChannelName,
                            100, getFilterOptions(), mLoadNewerIdentifier,
                            (MessageList messages) -> {
                                updateMessageList(() -> {
                                    mAdapter.addMessagesToBottom(messages.getMessages(),
                                            messages.getMessageIds());
                                    mLoadNewerIdentifier = messages.getNewer();
                                    mIsLoadingMore = false;
                                });
                            }, null);
                }
            }
        });

        mUnreadCtr.setOnClickListener((v) -> {
            ChannelNotificationManager mgr = mConnection.getNotificationManager().getChannelManager(mChannelName, true);
            MessageId msgId = mgr.getFirstUnreadMessage();
            int index = mAdapter.findMessageWithId(msgId);
            if (index != -1 && mRecyclerView.getLayoutManager() instanceof LinearLayoutManager)
                ((LinearLayoutManager) mRecyclerView.getLayoutManager()).scrollToPositionWithOffset(index, 0);
            else
                reloadMessages(msgId);
            mgr.clearUnreadMessages();
        });
        mUnreadDiscard.setOnClickListener((v) -> {
            ChannelNotificationManager mgr = mConnection.getNotificationManager().getChannelManager(mChannelName, true);
            mgr.clearUnreadMessages();
        });

        if (mAdapter != null) {
            mRecyclerView.setAdapter(mAdapter);

            LongPressSelectTouchListener selectTouchListener =
                    new LongPressSelectTouchListener(mRecyclerView);
            mAdapter.setMultiSelectListener(selectTouchListener);
            mRecyclerView.addOnItemTouchListener(selectTouchListener);

            if (!ChatSettings.shouldUseOnlyMultiSelectMode()) {
                ChatSelectTouchListener newSelectTouchListener =
                        new ChatSelectTouchListener(mRecyclerView);
                newSelectTouchListener.setMultiSelectListener(selectTouchListener);
                newSelectTouchListener.setActionModeStateCallback((android.view.ActionMode actionMode,
                                                                boolean b) -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                            actionMode.getType() == android.view.ActionMode.TYPE_FLOATING)
                        return;
                    ((ChatFragment) requireParentFragment()).setTabsHidden(b);
                });
                mAdapter.setSelectListener(newSelectTouchListener);
                mRecyclerView.addOnItemTouchListener(newSelectTouchListener);
            }
        } else if (mStatusAdapter != null) {
            mRecyclerView.setAdapter(mStatusAdapter);
        }

        if (getUserVisibleHint())
            ((ChatFragment) requireParentFragment()).getSendMessageHelper()
                    .setCurrentChannel(mChannelName);

        updateUnreadCounter();

        return rootView;
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();

        // Clean up ActionMode to prevent memory leak
        if (mMessagesActionModeCallback != null) {
            if (mMessagesActionModeCallback.mActionMode != null) {
                mMessagesActionModeCallback.mActionMode.finish();
            }
            mMessagesActionModeCallback = null;
        }

        synchronized (this) {
            mRecyclerView = null;
            mScrollToBottomFab = null;
        }
        if (mAdapter != null) {
            mAdapter.setSelectListener(null);
        }
        if (mConnection != null && getUserVisibleHint() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            IRCChooserTargetService.unsetChannel(mConnection.getUUID(), mChannelName);
    }

    private void reloadMessages(MessageId nearMessage) {
        if (mConnection == null || mConnection.getApiInstance() == null) {
            if (mAdapter != null) {
                mAdapter.setMessages(new java.util.ArrayList<>(), new java.util.ArrayList<>());
            }
            return;
        }
        boolean isPrivateChat = !IRCUtils.isChannel(mChannelName);
        if (ChatSettings.shouldHideJoinPartMessages() && !isPrivateChat)
            mMessageFilterOptions = sFilterJoinParts;
        else
            mMessageFilterOptions = null;
        mUnreadCheckedFirst = -1;
        mUnreadCheckedLast = -1;
        if (mConnection.getNotificationManager() != null) {
            mAdapter.setNewMessagesStart(mConnection.getNotificationManager()
                    .getChannelManager(mChannelName, true).getFirstUnreadMessage());
        }
        ResponseCallback<MessageList> cb = (MessageList messages) -> {
            Log.i(TAG, "Got message list for " + mChannelName + ": " +
                    messages.getMessages().size() + " messages");
            updateMessageList(() -> {
                mAdapter.setMessages(messages.getMessages(), messages.getMessageIds());
                if (mRecyclerView != null)
                    mRecyclerView.scrollToPosition(mAdapter.getItemCount() - 1);
                mLoadOlderIdentifier = messages.getOlder();
            });

            if (!mNeedsUnsubscribeMessages && mConnection != null && mConnection.getApiInstance() != null) {
                mConnection.getApiInstance().getMessageStorageApi().subscribeChannelMessages(mChannelName, ChatMessagesFragment.this, null, null);
                mNeedsUnsubscribeMessages = true;
            }
        };
        MessageStorageApi storage = mConnection.getApiInstance().getMessageStorageApi();
        if (storage == null) {
            if (mAdapter != null) {
                mAdapter.setMessages(new java.util.ArrayList<>(), new java.util.ArrayList<>());
            }
            return;
        }
        mLastStorageApi = storage;
        if (nearMessage != null) {
            storage.getMessagesNear(mChannelName, nearMessage,
                    getFilterOptions(), (MessageList messages) -> {
                        cb.onResponse(messages);
                        updateMessageList(() -> {
                            int index = mAdapter.findMessageWithId(nearMessage);
                            if (index != -1 && mRecyclerView != null && mRecyclerView.getLayoutManager() instanceof LinearLayoutManager) {
                                ((LinearLayoutManager) mRecyclerView.getLayoutManager()).scrollToPositionWithOffset(index, 0);
                            }
                            mLoadNewerIdentifier = messages.getNewer();
                        });
                    }, null);
        } else {
            storage.getMessages(mChannelName, 100,
                    getFilterOptions(), null, cb, null);
        }
    }

    private void updateUnreadCounter() {
        if (mConnection == null || mRecyclerView == null)
            return;
        ChannelNotificationManager mgr = mConnection.getNotificationManager().getChannelManager(mChannelName, true);
        int unread = mgr.getUnreadMessageCount();
        MessageId unreadMsg = mgr.getFirstUnreadMessage();
        if (unreadMsg == null && unread > 0) {
            unread = 0;
            mgr.clearUnreadMessages();
        }
        if (unread > 0) {
            int index = mAdapter.findMessageWithId(unreadMsg);
            RecyclerView.LayoutManager lm = mRecyclerView.getLayoutManager();
            View v = lm != null ? lm.findViewByPosition(index) : null;
            if (v != null && lm.isViewPartiallyVisible(v, true, true)) {
                unread = 0;
                mgr.clearUnreadMessages();
            }
            mAdapter.setNewMessagesStart(unreadMsg);
        }
        mUnreadCtr.setVisibility(View.GONE);
        if (unread > 0) {
            if (!Objects.equals(mUnreadCheckFor, unreadMsg)) {
                mUnreadCheckFor = unreadMsg;
                mUnreadCheckedFirst = -1;
                mUnreadCheckedLast = -1;
            }
            mUnreadCtr.setVisibility(View.VISIBLE);
            mUnreadText.setText(getResources().getQuantityString(R.plurals.unread_message_counter, unread, unread));
        }
    }

    private void checkForUnreadMessages() {
        if (mUnreadCtr.getVisibility() == View.GONE)
            return;
        LinearLayoutManager llm = (LinearLayoutManager) mRecyclerView.getLayoutManager();
        if (llm == null) return;
        int firstPos = llm.findFirstCompletelyVisibleItemPosition();
        int lastPos = llm.findLastCompletelyVisibleItemPosition();
        long firstId = firstPos != RecyclerView.NO_POSITION ? mAdapter.getItemId(firstPos) : -1;
        long lastId = lastPos != RecyclerView.NO_POSITION ? mAdapter.getItemId(lastPos) : -1;
        boolean found = false;
        if (mUnreadCheckedFirst == -1 && firstId != -1) {
            mUnreadCheckedFirst = firstId;
            mUnreadCheckedLast = firstId;
            found = checkItemForUnread(
                    mAdapter.getMessage(mAdapter.getItemPosition(firstId)), mUnreadCheckFor);
        }
        while (firstId != -1 && firstId < mUnreadCheckedFirst) {
            found |= checkItemForUnread(mAdapter.getMessage(
                    mAdapter.getItemPosition(mUnreadCheckedFirst)), mUnreadCheckFor);
            if (found)
                break;
            --mUnreadCheckedFirst;
        }
        while (lastId != -1 && lastId > mUnreadCheckedLast) {
            found |= checkItemForUnread(mAdapter.getMessage(
                    mAdapter.getItemPosition(mUnreadCheckedLast)), mUnreadCheckFor);
            if (found)
                break;
            ++mUnreadCheckedLast;
        }
        if (found) {
            ChannelNotificationManager mgr = mConnection.getNotificationManager()
                    .getChannelManager(mChannelName, true);
            mgr.clearUnreadMessages();
            mUnreadCtr.setVisibility(View.GONE);
            mUnreadCheckedFirst = -1;
            mUnreadCheckedLast = -1;
        }
    }

    private boolean checkItemForUnread(ChatMessagesAdapter.Item item, MessageId lookingFor) {
        if (item instanceof ChatMessagesAdapter.MessageItem) {
            return Objects.equals(((ChatMessagesAdapter.MessageItem) item).mMessageId, lookingFor);
        }
        return false;
    }

    @Override
    public void onUnreadMessageCountChanged(ServerConnectionInfo info, String channel, int messageCount, int oldMessageCount) {
        if (Objects.equals(channel, mChannelName)) {
            updateMessageList(this::updateUnreadCounter);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (getUserVisibleHint()) {
            mConnection.getNotificationManager().getChannelManager(mChannelName, true).setOpened(getContext(), true);
            mConnection.getNotificationManager().addUnreadMessageCountCallback(this);
            updateUnreadCounter();
        }
        if (mConnection != null && getUserVisibleHint() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            IRCChooserTargetService.setChannel(mConnection.getUUID(), mChannelName);
    }

    @Override
    public void onPause() {
        super.onPause();
        MainActivity activity = (MainActivity) getActivity();
        if (mConnection != null) {
            if (getUserVisibleHint() && (activity == null || !activity.isAppExiting()))
                mConnection.getNotificationManager().getChannelManager(mChannelName, true).setOpened(getContext(), false);
            if (getUserVisibleHint() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                IRCChooserTargetService.unsetChannel(mConnection.getUUID(), mChannelName);
            mConnection.getNotificationManager().removeUnreadMessageCountCallback(this);
        }
        mUnreadCtr.setVisibility(View.GONE);
    }

    @UiSettingChangeCallback(keys = {
            ChatSettings.PREF_FONT,
            ChatSettings.PREF_FONT_SIZE,
            ChatSettings.PREF_HIDE_JOIN_PART_MESSAGES,
            AppSettings.PREF_STORAGE_LIMIT_GLOBAL,
            ChatSettings.PREF_SCROLL_TO_BOTTOM_BUTTON,
            // it's enough to only register to the last format preference, as all preferences are always rewritten
            MessageFormatSettings.PREF_MESSAGE_FORMAT_EVENT_HOSTNAME
    })
    private void onSettingChanged() {
        if (mAdapter != null) {
            mAdapter.setMessageFont(ChatSettings.getFont(), ChatSettings.getFontSize());
            mAdapter.notifyDataSetChanged();
        }
        if (mStatusAdapter != null) {
            mStatusAdapter.setMessageFont(ChatSettings.getFont(), ChatSettings.getFontSize());
            mStatusAdapter.notifyDataSetChanged();
        }
        boolean hideJoinPart = ChatSettings.shouldHideJoinPartMessages();
        boolean isFiltering = mMessageFilterOptions != null;
        if (hideJoinPart != isFiltering && mChannelName != null) {
            reloadMessages(null);
        }
        updateScrollToBottomButtonVisibility();
    }

    private void updateParentCurrentChannel() {
        requireActivity().runOnUiThread(() -> {
            if (isAdded()) {
                ((ChatFragment) requireParentFragment())
                        .setCurrentChannelInfo(mChannelTopic,
                                mChannelTopicSetBy != null ? mChannelTopicSetBy.getNick() : null,
                                mChannelTopicSetOn, mMembers);
            }
        });
    }

    private void updateMessageList(Runnable r) {
        synchronized (this) {
            if (mRecyclerView != null) {
                mRecyclerView.post(() -> {
                    r.run();
                    updateScrollToBottomButtonVisibility();
                });
            } else {
                r.run();
            }
        }
    }

    public ServerConnectionInfo getConnectionInfo() {
        return mConnection;
    }

    public String getChannelName() {
        return mChannelName;
    }

    public boolean isServerStatus() {
        return mStatusAdapter != null;
    }

    private void scrollToBottom() {
        int i = Math.max(mLayoutManager.findLastVisibleItemPosition(), mLayoutManager.getPendingScrollPosition());
        int count = mAdapter == null ? mStatusAdapter.getItemCount() : mAdapter.getItemCount();
        if (i >= count - 2)
            mRecyclerView.scrollToPosition(count - 1);
    }

    public void jumpToBottom() {
        if (mLoadNewerIdentifier != null && mChannelName != null) {
            reloadMessages(null);
        } else if (mRecyclerView != null) {
            int count = mAdapter != null ? mAdapter.getItemCount() : (mStatusAdapter != null ? mStatusAdapter.getItemCount() : 0);
            if (count > 0) {
                mRecyclerView.scrollToPosition(count - 1);
            }
        }
        updateScrollToBottomButtonVisibility();
    }

    private void updateScrollToBottomButtonVisibility() {
        if (mScrollToBottomFab == null)
            return;
        if (!ChatSettings.isScrollToBottomButtonEnabled()) {
            mScrollToBottomFab.setVisibility(View.GONE);
            return;
        }
        if (mRecyclerView == null || (mAdapter == null && mStatusAdapter == null)) {
            mScrollToBottomFab.setVisibility(View.GONE);
            return;
        }
        boolean canScrollDown = mRecyclerView.canScrollVertically(1) || mLoadNewerIdentifier != null;
        if (canScrollDown) {
            if (!mIsFabDragging) {
                applySavedFabPosition();
            }
            if (mScrollToBottomFab.getVisibility() != View.VISIBLE) {
                mScrollToBottomFab.show(new FloatingActionButton.OnVisibilityChangedListener() {
                    @Override
                    public void onShown(FloatingActionButton fab) {
                        if (fab != null) {
                            fab.setScaleX(FAB_SCALE_FACTOR);
                            fab.setScaleY(FAB_SCALE_FACTOR);
                        }
                    }
                });
                mScrollToBottomFab.setScaleX(FAB_SCALE_FACTOR);
                mScrollToBottomFab.setScaleY(FAB_SCALE_FACTOR);
            }
        } else {
            if (mScrollToBottomFab.getVisibility() == View.VISIBLE) {
                mScrollToBottomFab.hide();
            }
        }
    }

    private float getSafeFloatPref(SharedPreferences prefs, String key, float defaultValue) {
        try {
            return prefs.getFloat(key, defaultValue);
        } catch (Exception e) {
            try {
                return (float) prefs.getInt(key, (int) defaultValue);
            } catch (Exception ex) {
                return defaultValue;
            }
        }
    }

    private void applySavedFabPosition() {
        if (mScrollToBottomFab == null || mIsFabDragging)
            return;
        SharedPreferences prefs = SettingsHelper.getPreferences();
        if (prefs == null)
            return;
        final float finalX = getSafeFloatPref(prefs, PREF_FAB_TRANSLATION_X, 0.0f);
        final float finalY = getSafeFloatPref(prefs, PREF_FAB_TRANSLATION_Y, 0.0f);

        mScrollToBottomFab.setScaleX(FAB_SCALE_FACTOR);
        mScrollToBottomFab.setScaleY(FAB_SCALE_FACTOR);

        mScrollToBottomFab.post(() -> {
            if (mScrollToBottomFab == null || mIsFabDragging)
                return;
            View parent = (View) mScrollToBottomFab.getParent();
            float x = finalX;
            float y = finalY;
            if (parent != null && parent.getWidth() > 0 && parent.getHeight() > 0) {
                float parentWidth = parent.getWidth();
                float parentHeight = parent.getHeight();
                float scaleX = mScrollToBottomFab.getScaleX();
                float scaleY = mScrollToBottomFab.getScaleY();
                float scaledHalfW = (mScrollToBottomFab.getWidth() * scaleX) / 2f;
                float scaledHalfH = (mScrollToBottomFab.getHeight() * scaleY) / 2f;
                float unscaledW = mScrollToBottomFab.getWidth();
                float unscaledH = mScrollToBottomFab.getHeight();
                float margin = 16f * mScrollToBottomFab.getResources().getDisplayMetrics().density;

                float minTransX = -(parentWidth - 2 * margin - (unscaledW / 2f + scaledHalfW));
                float maxTransX = 0f;
                float minTransY = -(parentHeight - 2 * margin - (unscaledH / 2f + scaledHalfH));
                float maxTransY = 0f;

                if (minTransX > maxTransX) minTransX = maxTransX;
                if (minTransY > maxTransY) minTransY = maxTransY;

                x = Math.max(minTransX, Math.min(maxTransX, x));
                y = Math.max(minTransY, Math.min(maxTransY, y));
            }
            mScrollToBottomFab.setTranslationX(x);
            mScrollToBottomFab.setTranslationY(y);
        });
    }

    private void saveFabPosition(float x, float y) {
        SharedPreferences prefs = SettingsHelper.getPreferences();
        if (prefs == null)
            return;
        prefs.edit()
                .putFloat(PREF_FAB_TRANSLATION_X, x)
                .putFloat(PREF_FAB_TRANSLATION_Y, y)
                .apply();
    }

    public void resetFabPosition() {
        SharedPreferences prefs = SettingsHelper.getPreferences();
        if (prefs != null) {
            prefs.edit()
                    .remove(PREF_FAB_TRANSLATION_X)
                    .remove(PREF_FAB_TRANSLATION_Y)
                    .apply();
        }
        if (mScrollToBottomFab != null) {
            mScrollToBottomFab.setTranslationX(0.0f);
            mScrollToBottomFab.setTranslationY(0.0f);
            mScrollToBottomFab.setScaleX(FAB_SCALE_FACTOR);
            mScrollToBottomFab.setScaleY(FAB_SCALE_FACTOR);
        }
    }

    private void showFabResetDialog() {
        if (getContext() == null)
            return;
        new AlertDialog.Builder(getContext())
                .setTitle(R.string.pref_title_scroll_to_bottom_button)
                .setMessage(R.string.fab_drag_hint)
                .setPositiveButton(R.string.action_ok, null)
                .setNeutralButton(R.string.pref_title_scroll_to_bottom_reset, (dialog, which) -> {
                    resetFabPosition();
                    Toast.makeText(getContext(), R.string.fab_reset_success, Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    @Override
    public void onMessage(String channel, MessageInfo messageInfo, MessageId messageId) {
        if (mChannelName == null || channel == null || !mChannelName.equalsIgnoreCase(channel))
            return;
        updateMessageList(() -> {
            if (mLoadNewerIdentifier != null)
                return;
            MessageFilterOptions opt = getFilterOptions();
            if (opt != null) {
                if (opt.restrictToMessageTypes != null &&
                        !opt.restrictToMessageTypes.contains(messageInfo.getType()))
                    return;
                if (opt.excludeMessageTypes != null &&
                        opt.excludeMessageTypes.contains(messageInfo.getType()))
                    return;
            }

            if (!getUserVisibleHint() && mAdapter.getNewMessagesStart() == null)
                mAdapter.setNewMessagesStart(messageId);
            mAdapter.appendMessage(messageInfo, messageId);
            if (mRecyclerView != null)
                scrollToBottom();
        });
    }

    @Override
    public void onStatusMessage(StatusMessageInfo statusMessageInfo) {
        updateMessageList(() -> {
            mStatusMessages.add(statusMessageInfo);
            mStatusAdapter.notifyItemInserted(mStatusMessages.size() - 1);
            if (mRecyclerView != null)
                scrollToBottom();
        });
    }

    @Override
    public void onMemberListChanged(List<NickWithPrefix> list) {
        this.mMembers = list;
        Collections.sort(list, (NickWithPrefix left, NickWithPrefix right) -> {
            if (left.getNickPrefixes() != null && right.getNickPrefixes() != null) {
                char leftPrefix = left.getNickPrefixes().get(0);
                char rightPrefix = right.getNickPrefixes().get(0);
                for (char c : ((ServerConnectionApi) mConnection.getApiInstance())
                        .getServerConnectionData().getSupportList().getSupportedNickPrefixes()) {
                    if (leftPrefix == c && rightPrefix != c)
                        return -1;
                    if (rightPrefix == c && leftPrefix != c)
                        return 1;
                }
            } else if (left.getNickPrefixes() != null || right.getNickPrefixes() != null)
                return left.getNickPrefixes() != null ? -1 : 1;
            return left.getNick().compareToIgnoreCase(right.getNick());
        });
        if (getUserVisibleHint())
            updateParentCurrentChannel();
    }

    @Override
    public void onTopicChanged(String topic, MessageSenderInfo topicSetBy, Date topicSetOn) {
        mChannelTopic = topic;
        mChannelTopicSetBy = topicSetBy;
        mChannelTopicSetOn = topicSetOn;
        if (getUserVisibleHint())
            updateParentCurrentChannel();
    }

    public void showMessagesActionMenu() {
        if (mMessagesActionModeCallback == null)
            mMessagesActionModeCallback = new MessagesActionModeCallback();
        if (mMessagesActionModeCallback.mActionMode == null)
            mMessagesActionModeCallback.mActionMode = ((MainActivity) requireActivity()).startSupportActionMode(mMessagesActionModeCallback);
    }

    public void hideMessagesActionMenu() {
        if (mMessagesActionModeCallback != null && mMessagesActionModeCallback.mActionMode != null) {
            mMessagesActionModeCallback.mActionMode.finish();
            mMessagesActionModeCallback.mActionMode = null;
        }
    }

    public void copySelectedMessages() {
        CharSequence messages = mAdapter.getSelectedMessages();
        ClipboardManager clipboard = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("IRC Messages", messages));
    }

    public void shareSelectedMessages() {
        CharSequence messages = mAdapter.getSelectedMessages();
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.putExtra(Intent.EXTRA_TEXT, messages);
        intent.setType("text/plain");
        mRecyclerView.getContext().startActivity(Intent.createChooser(intent,
                getString(R.string.message_share_title)));
    }

    public void deleteSelectedMessages() {
        List<MessageId> msgIds = mAdapter.getSelectedMessageIds();
        for (Long l : mAdapter.getSelectedItems()) {
            int pos = mAdapter.getItemPosition(l);
            ChatMessagesAdapter.Item i = mAdapter.getMessage(pos);
            if (i instanceof ChatMessagesAdapter.MessageItem) {
                ((ChatMessagesAdapter.MessageItem) i).mHidden = true;
                mAdapter.notifyItemChanged(pos);
            }
        }
        mConnection.getApiInstance().getMessageStorageApi().deleteMessages(mChannelName, msgIds,
                null, null);
    }

    public void clearHistory() {
        if (mAdapter != null) {
            List<MessageId> msgIds = mAdapter.getAllMessageIds();
            mAdapter.clearMessages();
            mConnection.getApiInstance().getMessageStorageApi().deleteMessages(mChannelName, msgIds,
                    null, null);
            mLoadOlderIdentifier = null;
            mLoadNewerIdentifier = null;
        } else if (mStatusAdapter != null) {
            mStatusMessages.clear();
            mStatusAdapter.setMessages(new StatusMessageList(mStatusMessages));
        }
    }


    private MessagesActionModeCallback mMessagesActionModeCallback;

    private class MessagesActionModeCallback implements ActionMode.Callback {

        public ActionMode mActionMode;

        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
            MenuInflater inflater = mode.getMenuInflater();
            inflater.inflate(R.menu.menu_context_messages_full, menu);
            if (isAdded() && getParentFragment() instanceof ChatFragment) {
                ((ChatFragment) getParentFragment()).setTabsHidden(true);
            }
            mActionMode = mode;
            return true;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
            return false;
        }

        @Override
        public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
            int id = item.getItemId();
            if (id == R.id.action_copy) {
                copySelectedMessages();
                mode.finish();
                return true;
            } else if (id == R.id.action_share) {
                shareSelectedMessages();
                mode.finish();
                return true;
            } else if (id == R.id.action_delete) {
                int cnt = mAdapter.getSelectedItems().size();
                new AlertDialog.Builder(requireContext())
                        .setTitle(R.string.action_delete_confirm_title)
                        .setMessage(getResources().getQuantityString(R.plurals.message_delete_confirm, cnt, cnt) + "\n\n" + getResources().getString(R.string.message_delete_confirm_note))
                        .setPositiveButton(R.string.action_delete, (di, w) -> {
                            deleteSelectedMessages();
                            mode.finish();
                        })
                        .setNegativeButton(R.string.action_cancel, null)
                        .show();
                return true;
            }
            return false;
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {
            if (isAdded() && getParentFragment() instanceof ChatFragment) {
            ((ChatFragment) getParentFragment()).setTabsHidden(false);
        }
        mAdapter.clearSelection();
        mActionMode = null;
        }

    }

}