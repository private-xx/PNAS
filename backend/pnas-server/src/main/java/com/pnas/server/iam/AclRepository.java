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

    /** 删除某主体(用户/组)的全部授权条目:组被删除时避免悬挂授权。 */
    void deleteByPrincipalTypeAndPrincipalId(AclEntry.PrincipalType principalType, UUID principalId);

    /** 某主体(用户/组)的全部授权条目:时间线据此展开"我可读节点"根集合。 */
    List<AclEntry> findByPrincipalTypeAndPrincipalId(AclEntry.PrincipalType principalType, UUID principalId);

    @Query(value = "select node_id from acl_entries where principal_type = 'GROUP' and principal_id = :groupId",
        nativeQuery = true)
    Set<UUID> findGroupNodeIds(@Param("groupId") UUID groupId);
}
