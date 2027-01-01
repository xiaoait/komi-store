package zed.rainxch.core.domain.network

import zed.rainxch.core.domain.model.mirror.NetworkKind

interface NetworkKindProvider {
    fun current(): NetworkKind
}
