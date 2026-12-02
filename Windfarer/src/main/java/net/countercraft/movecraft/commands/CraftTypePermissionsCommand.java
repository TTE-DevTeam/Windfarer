package net.countercraft.movecraft.commands;

import io.papermc.paper.command.brigadier.Commands;
import net.countercraft.movecraft.commands.argument.type.CraftTypeArgumentType;
import net.countercraft.movecraft.config.Settings;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.craft.type.TypeSafeCraftType;
import net.countercraft.movecraft.localisation.I18nSupport;
import net.countercraft.movecraft.util.ChatUtils;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.permissions.Permissible;
import org.jspecify.annotations.Nullable;

import java.util.List;

public class CraftTypePermissionsCommand {

    public static void register(final Commands commands) {
        commands.register(
                Commands.literal("crafttypepermissions")
                        .requires(source -> {
                            if (!source.getSender().hasPermission("movecraft.commands")) {
                                return false;
                            }
                            return source.getSender().hasPermission("movecraft.commands.crafttypepermissions");
                        })
                        .executes(
                                context -> {
                                    process(context.getSource().getExecutor(), context.getSource().getSender(), null);
                                    return com.mojang.brigadier.Command.SINGLE_SUCCESS;
                                }
                        )
                        .then(Commands.argument("type", new CraftTypeArgumentType(true))
                                .executes(context -> {
                                    TypeSafeCraftType craftType = context.getArgument("type", TypeSafeCraftType.class);
                                    process(context.getSource().getExecutor(), context.getSource().getSender(), craftType);
                                    return com.mojang.brigadier.Command.SINGLE_SUCCESS;
                                })
                        )
                        .build(),
                "Command to print out and check permissions",
                List.of("ctp", "crafttypeperms", "craftperms")
        );
    }

    private static <T extends Permissible & Audience> void process(@Nullable T executor, CommandSender sender, final @Nullable TypeSafeCraftType typeSafeCraftType) {
        // All feedback goes strictly to the sender, the executor is only the one whose permissions are checked
        if (typeSafeCraftType == null) {
            sender.sendMessage(ChatUtils.errorPrefix().append(I18nSupport.getInternationalisedComponent("No crafttype provided")));
            return;
        }
        final Permissible subject = executor != null ? executor : sender;
        final String worldName = subject instanceof Entity entity ? entity.getWorld().getName() : "";
        final boolean subjectIsSender = subject == sender;

        Component header = ChatUtils.commandPrefix()
                .append(I18nSupport.getInternationalisedComponent("Permissions for crafttype"))
                .append(Component.text(" "))
                .append(Component.text(typeSafeCraftType.getName(), NamedTextColor.YELLOW));
        if (!subjectIsSender && subject instanceof CommandSender subjectSender) {
            header = header
                    .append(Component.text(" (", NamedTextColor.GRAY))
                    .append(Component.text(subjectSender.getName(), NamedTextColor.WHITE))
                    .append(Component.text(")", NamedTextColor.GRAY));
        }
        sender.sendMessage(header);

        // Piloting and creating are only checked if the type/server requires it, everything else is always checked
        sendEntry(sender, subject, "Permission - Pilot", typeSafeCraftType.get(PropertyKeys.PERMISSION_NODE_PILOT),
                typeSafeCraftType.get(PropertyKeys.REQUIRE_PERM_FOR_ASSEMBLY, worldName));
        sendEntry(sender, subject, "Permission - Create", typeSafeCraftType.get(PropertyKeys.PERMISSION_NODE_CREATE),
                Settings.RequireCreatePerm);
        sendEntry(sender, subject, "Permission - Move", typeSafeCraftType.get(PropertyKeys.PERMISSION_NODE_MOVE), true);
        sendEntry(sender, subject, "Permission - Rotate", typeSafeCraftType.get(PropertyKeys.PERMISSION_NODE_ROTATE), true);
        sendEntry(sender, subject, "Permission - Scuttle", typeSafeCraftType.get(PropertyKeys.PERMISSION_NODE_SCUTTLE), true);
    }

    /**
     * Prints one line: label and whether the subject can use it. Green: allowed, red: denied.
     * Hovering shows the permission node, clicking copies it to the clipboard.
     */
    private static void sendEntry(CommandSender sender, Permissible subject, String labelKey, String permissionNode, boolean enforced) {
        final boolean hasNode = !permissionNode.isBlank();
        final boolean required = enforced && hasNode;
        final boolean allowed = !required || subject.hasPermission(permissionNode);

        Component status;
        if (!allowed) {
            status = Component.text("✘ ", NamedTextColor.RED)
                    .append(I18nSupport.getInternationalisedComponent("Permission - Denied"));
        } else {
            status = Component.text("✔ ", NamedTextColor.GREEN)
                    .append(I18nSupport.getInternationalisedComponent("Permission - Allowed"));
            if (!required) {
                // Usable without having the node: keep the hint gray
                status = status
                        .append(Component.text(" (", NamedTextColor.GRAY))
                        .append(I18nSupport.getInternationalisedComponent("Permission - Not required").color(NamedTextColor.GRAY))
                        .append(Component.text(")", NamedTextColor.GRAY));
            }
        }

        Component hover;
        if (hasNode) {
            hover = Component.text(permissionNode, NamedTextColor.AQUA)
                    .append(Component.newline())
                    .append(I18nSupport.getInternationalisedComponent("Permission - Click to copy").color(NamedTextColor.GRAY));
        } else {
            hover = I18nSupport.getInternationalisedComponent("Permission - No node configured").color(NamedTextColor.GRAY);
        }
        status = status.hoverEvent(HoverEvent.showText(hover));
        if (hasNode) {
            status = status.clickEvent(ClickEvent.copyToClipboard(permissionNode));
        }

        sender.sendMessage(Component.text("  ")
                .append(I18nSupport.getInternationalisedComponent(labelKey).color(NamedTextColor.GOLD))
                .append(Component.text(": ", NamedTextColor.GRAY))
                .append(status));
    }


}
