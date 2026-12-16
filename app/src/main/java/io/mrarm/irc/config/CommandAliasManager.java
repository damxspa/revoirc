package io.mrarm.irc.config;

import android.content.Context;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.mrarm.chatlib.irc.ServerConnectionData;
import io.mrarm.irc.util.CommandAliasSyntaxParser;
import io.mrarm.irc.util.SimpleTextVariableList;

public class CommandAliasManager {

    public static Pattern mMatchVariablesRegex = Pattern.compile("(?<!\\\\)\\$\\{(.*?)\\}");

    public static final String ALIASES_PATH = "command_aliases.json";

    public static final String VAR_CTCP_DELIM = "ctcp_delim";
    public static final String VAR_CTCP_DELIM_VALUE = "\001";

    public static final String VAR_CHANNEL = "channel";
    public static final String VAR_MYNICK = "nick";
    public static final String VAR_ARGS = "args";

    private static final SimpleTextVariableList sDefaultVariables;
    private static final List<CommandAlias> sDefaultAliases;

    private static volatile CommandAliasManager sInstance;

    private final Context mContext;
    private List<CommandAlias> mUserAliases;

    static {
        sDefaultVariables = new SimpleTextVariableList();
        sDefaultVariables.set(VAR_CTCP_DELIM, VAR_CTCP_DELIM_VALUE);

        sDefaultAliases = new ArrayList<>();
        sDefaultAliases.add(CommandAlias.raw("raw", "<command...>", "${command}"));
        CommandAlias joinAlias = CommandAlias.raw("join", "<channels> [keys]", "JOIN ${channels} ${keys}");
        joinAlias.disableArgAutocomplete = true;
        sDefaultAliases.add(joinAlias);
        sDefaultAliases.add(CommandAlias.raw("part", "[channel] [message...]", "PART ${channel} :${message}"));
        sDefaultAliases.add(CommandAlias.raw("nick", "<new-nick>", "NICK ${new-nick}"));
        sDefaultAliases.add(CommandAlias.message("msg", "<target> <message...>", "${target}", "${message}"));
        sDefaultAliases.add(CommandAlias.message("me", "<message...>", "${channel}", "${ctcp_delim}ACTION ${message}${ctcp_delim}"));
        sDefaultAliases.add(CommandAlias.raw("kick", "[channel] <member> [message...]", "KICK ${channel} ${member} :${message}"));
        sDefaultAliases.add(CommandAlias.raw("mode", "<target> <modes> [args...]", "MODE ${target} ${modes} ${args}"));
        sDefaultAliases.add(CommandAlias.raw("topic", "[text...]", "TOPIC ${channel} :${text}"));
        sDefaultAliases.add(CommandAlias.raw("whois", "<user>", "WHOIS ${user}"));
        sDefaultAliases.add(CommandAlias.raw("away", "[message...]", "AWAY :${message}"));
        sDefaultAliases.add(CommandAlias.raw("quit", "[message...]", "QUIT :${message}"));
    }

    public static CommandAliasManager getInstance(Context context) {
        if (sInstance == null) {
            synchronized (CommandAliasManager.class) {
                if (sInstance == null) {
                    sInstance = new CommandAliasManager(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    public static List<CommandAlias> getDefaultAliases() {
        return sDefaultAliases;
    }

    public CommandAliasManager(Context context) {
        mContext = context.getApplicationContext();
        mUserAliases = new ArrayList<>();
        loadUserSettings();
    }

    public void loadUserSettings(Reader reader) {
        UserAliasesSettings settings = SettingsHelper.getGson().fromJson(reader,
                UserAliasesSettings.class);
        if (settings != null && settings.userAliases != null) {
            mUserAliases = settings.userAliases;
        } else {
            mUserAliases = new ArrayList<>();
        }
    }

    public void loadUserSettings() {
        File file = new File(mContext.getFilesDir(), ALIASES_PATH);
        if (!file.exists())
            return;
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            loadUserSettings(reader);
        } catch (Exception ignored) {
        }
    }

    public void saveUserSettings(Writer writer) {
        UserAliasesSettings settings = new UserAliasesSettings();
        settings.userAliases = mUserAliases;
        SettingsHelper.getGson().toJson(settings, writer);
    }

    public boolean saveUserSettings() {
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(
                new File(mContext.getFilesDir(), ALIASES_PATH)))) {
            saveUserSettings(writer);
            return true;
        } catch (IOException ignored) {
        }
        return false;
    }

    private static class UserAliasesSettings {

        List<CommandAlias> userAliases;

    }

    public List<CommandAlias> getUserAliases() {
        return mUserAliases;
    }

    public CommandAlias findCommandAlias(String name, String syntax) {
        for (CommandAlias a : mUserAliases) {
            if (a.name.equalsIgnoreCase(name) && Objects.equals(a.syntax, syntax))
                return a;
        }
        for (CommandAlias a : sDefaultAliases) {
            if (a.name.equalsIgnoreCase(name) && Objects.equals(a.syntax, syntax))
                return a;
        }
        return null;
    }

    public CommandAlias findCommandAlias(ServerConnectionData connectionData, String[] args) {
        for (CommandAlias a : mUserAliases) {
            if (a.name.equalsIgnoreCase(args[0]) && a.checkSyntaxMatches(connectionData, args))
                return a;
        }
        for (CommandAlias a : sDefaultAliases) {
            if (a.name.equalsIgnoreCase(args[0]) && a.checkSyntaxMatches(connectionData, args))
                return a;
        }
        return null;
    }

    private String processVariables(String str, SimpleTextVariableList variables) {
        Matcher matcher = mMatchVariablesRegex.matcher(str);
        StringBuffer buf = new StringBuffer();
        while (matcher.find()) {
            String text = matcher.group(1);
            if (text == null) continue;
            String replaceWith = variables.get(text);
            if (replaceWith == null)
                replaceWith = sDefaultVariables.get(text);
            if (replaceWith == null)
                replaceWith = "";
            matcher.appendReplacement(buf, Matcher.quoteReplacement(replaceWith));
        }
        matcher.appendTail(buf);
        return buf.toString();
    }

    private final List<CommandAlias> mAliasesStack = new ArrayList<>();

    public ProcessCommandResult processCommand(ServerConnectionData connectionData,
                                               String command, SimpleTextVariableList vars) {
        String[] args = command.split(" ");
        CommandAlias alias = findCommandAlias(connectionData, args);
        if (alias == null)
            return null;
        SimpleTextVariableList varsCopy = new SimpleTextVariableList(vars);
        if (alias.mode == CommandAlias.MODE_CLIENT) {
            synchronized (mAliasesStack) {
                if (mAliasesStack.contains(alias))
                    throw new RuntimeException("Commands cannot be recursive");
            }
        }

        String[] argsVar = new String[args.length - 1];
        System.arraycopy(args, 1, argsVar, 0, argsVar.length);
        varsCopy.set(VAR_ARGS, Arrays.asList(argsVar), " ");
        alias.getSyntaxParser().process(connectionData, args, 1, varsCopy);
        String processedText = processVariables(alias.text, varsCopy);
        if (alias.mode == CommandAlias.MODE_RAW) {
            return ProcessCommandResult.raw(processedText);
        } else if (alias.mode == CommandAlias.MODE_CLIENT) {
            if (processedText.startsWith("/"))
                processedText = processedText.substring(1);
            synchronized (mAliasesStack) {
                mAliasesStack.add(alias);
            }
            try {
                ProcessCommandResult ret = processCommand(connectionData, processedText, varsCopy);
                if (ret == null)
                    throw new RuntimeException("Failed to process subcommand");
                return ret;
            } finally {
                synchronized (mAliasesStack) {
                    mAliasesStack.remove(mAliasesStack.size() - 1);
                }
            }
        } else if (alias.mode == CommandAlias.MODE_MESSAGE) {
            String processedChannel = processVariables(alias.channel, varsCopy);
            return ProcessCommandResult.message(processedChannel, processedText);
        }
        throw new RuntimeException("Internal error");
    }


    public static class CommandAlias {

        public static final int MODE_MESSAGE = 0;
        public static final int MODE_CLIENT = 1;
        public static final int MODE_RAW = 2;

        public String name;
        public String syntax;
        public String text;
        public int mode;
        public String channel;
        private transient CommandAliasSyntaxParser syntaxParser;
        public boolean disableArgAutocomplete = false;

        public CommandAlias() {
        }

        public CommandAliasSyntaxParser getSyntaxParser() {
            if (syntaxParser != null && Objects.equals(syntaxParser.getSyntax(), syntax))
                return syntaxParser;
            try {
                syntaxParser = new CommandAliasSyntaxParser(syntax);
            } catch (ParseException ignored) {
            }
            return syntaxParser;
        }

        public boolean checkSyntaxMatches(ServerConnectionData info, String[] args) {
            CommandAliasSyntaxParser parser = getSyntaxParser();
            if (parser == null)
                return false;
            return parser.matches(info, args, 1);
        }

        public static CommandAlias raw(String name, String syntax, String text) {
            CommandAlias ret = new CommandAlias();
            ret.name = name;
            ret.syntax = syntax;
            ret.text = text;
            ret.mode = MODE_RAW;
            return ret;
        }

        public static CommandAlias message(String name, String syntax, String channel, String message) {
            CommandAlias ret = new CommandAlias();
            ret.name = name;
            ret.syntax = syntax;
            ret.text = message;
            ret.channel = channel;
            ret.mode = MODE_MESSAGE;
            return ret;
        }

    }

    public static class ProcessCommandResult {

        public int mode;
        public String channel;
        public String text;

        public static ProcessCommandResult raw(String text) {
            ProcessCommandResult ret = new ProcessCommandResult();
            ret.mode = CommandAlias.MODE_RAW;
            ret.text = text;
            return ret;
        }

        public static ProcessCommandResult message(String channel, String text) {
            ProcessCommandResult ret = new ProcessCommandResult();
            ret.mode = CommandAlias.MODE_MESSAGE;
            ret.channel = channel;
            ret.text = text;
            return ret;
        }

    }

}
