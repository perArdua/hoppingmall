rootProject.name = "settlement-service"

val commonPath = if (file("../hoppingmall-common").exists()) "../hoppingmall-common"
    else if (file("/hoppingmall-common").exists()) "/hoppingmall-common"
    else null

commonPath?.let { includeBuild(it) }

val protoPath = if (file("../hoppingmall-proto").exists()) "../hoppingmall-proto"
    else if (file("/hoppingmall-proto").exists()) "/hoppingmall-proto"
    else null

protoPath?.let { includeBuild(it) }
