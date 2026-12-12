package com.pnas.server.backup;

import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** 按实际父链识别，也适用于尚未恢复的节点。设备吊销不解除既有备份的保护。 */
@Component
@Transactional(readOnly = true)
public class BackupPathPolicy {
    static final String BACKUP_NAME = "自动备份";

    public enum Zone {
        ORDINARY, BACKUP_ROOT, DEVICE_ROOT, DESCENDANT;

        public boolean protectedRoot() {
            return this == BACKUP_ROOT || this == DEVICE_ROOT;
        }
    }

    private final NodeRepository nodes;
    private final DeviceRepository devices;

    public BackupPathPolicy(NodeRepository nodes, DeviceRepository devices) {
        this.nodes = nodes;
        this.devices = devices;
    }

    public Zone classify(UUID id) {
        return classify(nodes.findAncestorChain(id));
    }

    public static boolean isBackupLocation(Node parent, String name) {
        return parent.getParent() == null && parent.getKind() == Node.Kind.DIR && BACKUP_NAME.equals(name);
    }

    public Zone classify(List<Node> chain) {
        if (chain.isEmpty()) return Zone.ORDINARY;
        return classifyChild(chain.getFirst(), chain.subList(1, chain.size()));
    }

    /** 列目录时复用已验证的父链，避免为每个子项再次查祖先。 */
    public Zone classifyChild(Node node, List<Node> parents) {
        if (parents.isEmpty()) return Zone.ORDINARY;
        Node home = parents.getLast();
        Node backup = parents.size() == 1 ? node : parents.get(parents.size() - 2);
        if (backup.getKind() != Node.Kind.DIR || !isBackupLocation(home, backup.getName())) return Zone.ORDINARY;
        if (parents.size() == 1) return Zone.BACKUP_ROOT;
        if (parents.size() == 2 && node.getKind() == Node.Kind.DIR
                && isDevice(node.getName(), home.getOwner().getId())) return Zone.DEVICE_ROOT;
        return Zone.DESCENDANT;
    }

    private boolean isDevice(String name, UUID ownerId) {
        UUID id;
        try {
            id = UUID.fromString(name);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        return id.toString().equals(name) && devices.findByIdAndUserId(id, ownerId).isPresent();
    }
}
