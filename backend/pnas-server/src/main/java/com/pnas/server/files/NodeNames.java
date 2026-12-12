package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.common.error.BusinessException;
import org.springframework.http.HttpStatus;

public final class NodeNames {
    private NodeNames() {}

    /** 只校验单段名称，不能悄悄改掉备份源文件名。 */
    public static String validate(String name) {
        if (name == null || name.isBlank() || name.equals(".") || name.equals("..")
                || name.contains("/") || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "节点名称无效");
        }
        return name;
    }
}
