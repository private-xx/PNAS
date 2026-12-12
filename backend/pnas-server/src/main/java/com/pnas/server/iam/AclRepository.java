package com.pnas.server.iam;

import com.pnas.server.iam.domain.AclEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface AclRepository extends JpaRepository<AclEntry, UUID> {
    List<AclEntry> findByNodeId(UUID nodeId);
    List<AclEntry> findByNodeIdIn(Collection<UUID> nodeIds);
    void deleteByNodeId(UUID nodeId);

    // 候选不代表有效授权，使用前还要复核活动链和全链拒绝。
    @Query(value = """
        select distinct a.node_id from acl_entries a join nodes n on n.id = a.node_id
        where n.kind = 'DIR' and n.owner_id <> :userId and n.trashed_at is null
          and a.perms like '%r%' and (
            (a.principal_type = 'USER' and a.principal_id = :userId) or
            (a.principal_type = 'GROUP' and a.principal_id in
                (select group_id from group_members where user_id = :userId)))
        """, nativeQuery = true)
    Set<UUID> findDirectRoots(@Param("userId") UUID userId);

    interface TargetRow {
        String getPrincipalType();
        UUID getPrincipalId();
        String getDisplayName();
    }

    @Query(value = """
        select kind as "principalType", id as "principalId", label as "displayName" from (
            select 'USER' as kind, id, display_name as label from users where status = 'ACTIVE'
            union all
            select 'GROUP', id, name from groups
        ) candidates
        where strpos(lower(label), lower(:q)) > 0
        order by lower(label), kind, id limit 20
        """, nativeQuery = true)
    List<TargetRow> findTargets(@Param("q") String q);

    /** 删除某主体(用户/组)的全部授权条目:组被删除时避免悬挂授权。 */
    void deleteByPrincipalTypeAndPrincipalId(AclEntry.PrincipalType principalType, UUID principalId);

    /** 某主体(用户/组)的全部授权条目:时间线据此展开"我可读节点"根集合。 */
    List<AclEntry> findByPrincipalTypeAndPrincipalId(AclEntry.PrincipalType principalType, UUID principalId);

    @Query(value = "select node_id from acl_entries where principal_type = 'GROUP' and principal_id = :groupId",
        nativeQuery = true)
    Set<UUID> findGroupNodeIds(@Param("groupId") UUID groupId);
}
