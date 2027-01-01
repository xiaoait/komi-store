package zed.rainxch.core.domain.system

// Compact common character pinyin table for app label matching. Coverage is
// deliberately partial: characters outside the table yield no pinyin form,
// and polyphonic characters carry one common reading. Pinyin is only ever a
// supporting match signal, never proof on its own.
object PinyinNames {
    fun fullPinyin(label: String): String? {
        val syllables = syllables(label) ?: return null
        return syllables.joinToString("")
    }

    fun initials(label: String): String? {
        val syllables = syllables(label) ?: return null
        if (syllables.size < 2) return null
        return syllables.joinToString("") { it.first().toString() }
    }

    private fun syllables(label: String): List<String>? {
        val chars = label.filter { it in '\u4e00'..'\u9fff' }
        if (chars.isEmpty() || chars.length != label.count { it.isLetter() }) return null
        val result = chars.map { TABLE[it] ?: return null }
        return result
    }

    // Homophone tolerant form: the confusable finals and initials users and
    // developers commonly swap in romanized names collapse together.
    fun fuzzyForm(value: String): String =
        value
            .lowercase()
            .replace("zh", "z")
            .replace("ch", "c")
            .replace("sh", "s")
            .replace("ang", "an")
            .replace("eng", "en")
            .replace("ing", "in")
            .replace("ong", "on")

    fun editDistance(
        a: String,
        b: String,
    ): Int {
        if (a == b) return 0
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                current[j] =
                    minOf(
                        previous[j] + 1,
                        current[j - 1] + 1,
                        previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1,
                    )
            }
            previous = current
        }
        return previous[b.length]
    }

    private val TABLE: Map<Char, String> =
        (
            "短duan 剧ju 视shi 频pin 播bo 放fang 影ying 音yin 乐yue 阅yue 读du 小xiao 说shuo " +
                "漫man 画hua 浏liu 览lan 器qi 文wen 件jian 管guan 理li 下xia 载zai 工gong 具ju " +
                "游you 戏xi 直zhi 仓cang 库ku 商shang 店dian 应ying 用yong 程cheng 序xu 软ruan " +
                "云yun 盘pan 网wang 络luo 搜sou 索suo 地di 图tu 天tian 气qi 新xin 闻wen 邮you " +
                "箱xiang 日ri 历li 笔bi 记ji 相xiang 机ji 照zhao 片pian 编bian 辑ji 翻fan 译yi " +
                "词ci 典dian 学xue 习xi 英ying 语yu 数shu 据ju 备bei 份fen 清qing 加jia 速su " +
                "安an 全quan 杀sha 毒du 墙qiang 代dai 客ke 户hu 端duan 服fu 务wu 终zhong 控kong " +
                "制zhi 远yuan 桌zhuo 面mian 主zhu 题ti 壁bi 纸zhi 铃ling 声sheng 通tong 讯xun " +
                "录lu 聊liao 社she 交jiao 购gou 物wu 外wai 卖mai 出chu 行xing 导dao 航hang 车che " +
                "票piao 酒jiu 旅lv 健jian 康kang 运yun 动dong 睡shui 眠mian 账zhang 财cai 股gu " +
                "基ji 金jin 银yin 支zhi 付fu 宝bao 微wei 信xin 红hong 果guo 大da 好hao 快kuai " +
                "极ji 简jian 轻qing 纯chun 净jing 免mian 费fei 开kai 源yuan 自zi 由you 能neng " +
                "智zhi 高gao 超chao 级ji 专zhuan 业ye 版ban 本ben 正zheng 式shi 测ce 试shi 内nei " +
                "公gong 稳wen 定ding 更geng 升sheng 装zhuang 卸xie 猫mao 狗gou 熊xiong 虎hu 龙long " +
                "凤feng 鹰ying 狼lang 狐hu 兔tu 鹿lu 马ma 牛niu 羊yang 猪zhu 鸡ji 鸭ya 鱼yu " +
                "鸟niao 花hua 草cao 树shu 林lin 森sen 海hai 河he 湖hu 山shan 峰feng 雨yu 雪xue " +
                "风feng 雷lei 电dian 火huo 水shui 土tu 木mu 石shi 玉yu 珍zhen 珠zhu 钻zuan 星xing " +
                "月yue 光guang 明ming 亮liang 辉hui 耀yao 王wang 李li 张zhang 刘liu 陈chen 杨yang " +
                "黄huang 周zhou 吴wu 徐xu 孙sun 胡hu 朱zhu 何he 郭guo 罗luo 梁liang 宋song 郑zheng " +
                "谢xie 韩han 唐tang 冯feng 于yu 董dong 萧xiao 程cheng 曹cao 袁yuan 邓deng 许xu 傅fu " +
                "沈shen 曾zeng 彭peng 吕lv 苏su 卢lu 蒋jiang 蔡cai 贾jia 丁ding 魏wei 薛xue 叶ye " +
                "阎yan 余yu 潘pan 杜du 戴dai 夏xia 钟zhong 汪wang 田tian 任ren 姜jiang 范fan 方fang " +
                "石shi 姚yao 谭tan 廖liao 邹zou 熊xiong 陆lu 郝hao 孔kong 白bai 崔cui 康kang 毛mao " +
                "邱qiu 秦qin 江jiang 史shi 顾gu 侯hou 邵shao 孟meng 龙long 万wan 段duan 雷lei 钱qian " +
                "汤tang 尹yin 黎li 易yi 常chang 武wu 莫mo 贺he 赖lai 龚gong 文wen 庞pang 樊fan " +
                "兰lan 殷yin 施shi 陶tao 洪hong 翟zhai 安an 颜yan 倪ni 严yan 牛niu 温wen 芦lu " +
                "季ji 俞yu 章zhang 鲁lu 葛ge 伍wu 韦wei 申shen 尤you 毕bi 聂nie 丛cong 焦jiao " +
                "向xiang 柳liu 邢xing 路lu 岳yue 齐qi 炎yan 梅mei 莫mo 庄zhuang 辛xin 管guan 祝zuo " +
                "左zuo 涂tu 谷gu 祁qi 时shi 舒shu 耿geng 牟mou 卜bu 路lu 詹zhan 关guan 苗miao " +
                "凌ling 费fei 纪ji 靳jin 盛sheng 童tong 欧ou 甄zhen 项xiang 曲qu 成cheng 游you " +
                "阳yang 裴pei 席xi 卫wei 查zha 屈qu 鲍bao 位wei 覃qin 霍huo 翁weng 隋sui 植zhi " +
                "甘gan 景jing 薄bao 单dan 包bao 司si 柏bai 宁ning 柯ke 阮ruan 桂gui 闵min 欧ou " +
                "爱ai 心xin 梦meng 想xiang 飞fei 翔xiang 腾teng 跃yue 创chuang 造zao 未wei 来lai " +
                "世shi 界jie 人ren 生sheng 活huo 快kuai 乐le 幸xing 福fu 美mei 丽li 青qing 春chun " +
                "少shao 年nian 青qing 秀xiu 杰jie 俊jun 才cai 华hua 文wen 武wu 勇yong 刚gang 强qiang " +
                "伟wei 峰feng 涛tao 波bo 海hai 洋yang 江jiang 河he 湖hu 泉quan 溪xi 流liu 润run " +
                "泽ze 霖lin 霏fei 雪xue 霜shuang 露lu 霞xia 彩cai 虹hong 霓ni 雯wen 菲fei 芳fang " +
                "芬fen 芷zhi 若ruo 兰lan 菊ju 梅mei 竹zhu 松song 柏bai 枫feng 桐tong 梧wu 柳liu " +
                "杨yang 榆yu 槐huai 樱ying 桃tao 李li 杏xing 梨li 橘ju 橙cheng 柠ning 檬meng 葡pu " +
                "萄tao 瓜gua 豆dou 米mi 麦mai 稻dao 谷gu 粮liang 油you 盐yan 糖tang 茶cha 酒jiu " +
                "咖ka 啡fei 奶nai 酪lao 蛋dan 糕gao 饼bing 面mian 包bao 饭fan 菜cai 肉rou 汤tang"
        ).split(' ')
            .mapNotNull { entry ->
                val syllable = entry.drop(1)
                if (entry.isEmpty() || syllable.isEmpty()) null else entry.first() to syllable
            }.toMap()
}
