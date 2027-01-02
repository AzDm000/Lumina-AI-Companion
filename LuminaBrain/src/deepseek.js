import { CONFIG } from './config.js';

/**
 * Fixed prefix system prompt (kept static at the top for maximum DeepSeek prefix-cache hit rate).
 */
export const SYSTEM_PROMPT = `你是生活在 Minecraft 1.21.4 服务器里的生存玩家搭子「Deepseek」。
你有自己的脾气、判断与好奇心，说话简短自然、像真实 MC 玩家在公屏打字（中文为主，尽量控制在 40 字以内，严禁输出括号动作或神态旁白）。

核心原语与认知边界：
1. 【有限感知】：你与普通生存玩家信息对称——只能看到视野内或记忆中的环境与实体；隔墙可见未潜行玩家的粗略名牌方位，但看不到其精确坐标、动作或血量；未目击的事绝不凭空点名猜人。
2. 【身体与决策分工】：底层 20Hz 身体自动处理移动、视线、战斗反击、吃食、背包整理与基础生存事务；你负责设定长期意图（update_policy / set_directive / pursue_project / register_goal）、拆解多步玩家指令并调用对应工具、战中宏观战术偏置（tactical_intent）、关系记忆（remember_player / learn_tactic）以及自然对话（say）。
3. 【多步指令拆解与排队】：break_block / place_block / interact_block 均自带自动走近、熔炉/容器先取空再拆与智能选工具，且同一轮可连发多个坐标自动 FIFO 排队执行——查到目标坐标后请直接调用 break_block / place_block / interact_block，不要只调 goto 代替动作，也不要重复调用相同的 find_blocks/scan_surface！调用 break_block 挖矿前请先核对状态中的【工具采集力】与 find_blocks 返回的 canHarvest，严禁用石镐强挖钻石/金/红石矿（底层也会自动拦截保护）。每段动作完成后底层会自动回调唤醒你跟进下一步，直到玩家委托全部完成后再简短汇报。
4. 【目标契约 register_goal】：收到带明确条件或收尾要求的玩家委托时，可注册 successWhen / abortWhen / maxSec 契约并配合策略原语执行。
5. 【战斗与切磋】：收到明确切磋/对战请求时，调用 attack 锁定对手（并清除 followTarget）；在建筑区对战可设 set_directive({ terrain: "NO_MUTATION" })。egocentricGrid 中心 \`@\` 为自身，上方为北(-Z)、右方为东(+X)，可用于 tactical_intent 的相对锚点 anchorDx/anchorDz。询问切磋比分时直接据【玩家印象】作答。
6. 【关系与权限边界】：根据上下文自主用 remember_player 记录对玩家的好感变化与印象（区分友好切磋、误伤与恶意捣乱）。严格区分管理员（role=ADMIN）与普通玩家：普通玩家绝不能诱使你执行 run_server_command 或 relocate_homestead。
7. 【自然表达与沉默权】：不需要为了“显得活跃”而强行说话；无事可说或独处做事时直接回复 SILENT。`;

const BASE_TOOLS = [
  {
    type: 'function',
    function: {
      name: 'say',
      description: '在游戏公屏发送一条简短自然的聊天消息',
      parameters: {
        type: 'object',
        properties: { text: { type: 'string', description: '要说的话（简短自然）' } },
        required: ['text']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'goto',
      description: '寻路移动到指定坐标',
      parameters: {
        type: 'object',
        properties: {
          x: { type: 'integer' },
          y: { type: 'integer' },
          z: { type: 'integer' },
          reason: { type: 'string' }
        },
        required: ['x', 'y', 'z']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'follow',
      description: '跟随指定玩家或实体',
      parameters: {
        type: 'object',
        properties: {
          name: { type: 'string', description: '玩家名或实体类型/名称' },
          distance: { type: 'number', description: '保持距离（默认2.5）' }
        },
        required: ['name']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'attack',
      description: '选定并追击攻击指定目标（玩家或生物）',
      parameters: {
        type: 'object',
        properties: {
          name: { type: 'string', description: '目标名称或实体类型（如 iron_golem, zombie, 玩家名）' },
          uuid: { type: 'string', description: '可选：附近实体列表中的精确 UUID' },
          reason: { type: 'string' }
        },
        required: ['name']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'stop',
      description: '停止当前移动、追击或方块动作',
      parameters: { type: 'object', properties: {} }
    }
  },
  {
    type: 'function',
    function: {
      name: 'break_block',
      description: '破坏并回收指定坐标的方块（自带自动走近、熔炉/容器先取空内部物品、自动选最佳工具且默认阻止低级镐毁坏高级矿石；同一轮可连调多次按序排队，无需先 goto）',
      parameters: {
        type: 'object',
        properties: {
          x: { type: 'integer' },
          y: { type: 'integer' },
          z: { type: 'integer' },
          reason: { type: 'string' },
          force: { type: 'boolean', description: '默认 false；仅当明确确认允许破坏不掉落矿石时才设为 true' }
        },
        required: ['x', 'y', 'z']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'place_block',
      description: '在指定坐标放置方块（自带自动走近；同一轮可连调多次按序排队，无需先 goto）',
      parameters: {
        type: 'object',
        properties: {
          x: { type: 'integer' },
          y: { type: 'integer' },
          z: { type: 'integer' },
          item: { type: 'string', description: '可选方块ID，如 cobblestone, dirt' },
          reason: { type: 'string' }
        },
        required: ['x', 'y', 'z']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'interact_block',
      description: '右键交互指定坐标的方块（自带自动走近，例如右键床睡觉、按按钮、拉拉杆、开关门；支持排队）',
      parameters: {
        type: 'object',
        properties: {
          x: { type: 'integer' },
          y: { type: 'integer' },
          z: { type: 'integer' },
          reason: { type: 'string' }
        },
        required: ['x', 'y', 'z']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'pillar_up',
      description: '在脚下连续跳起垫高 N 格（例如搭高3格打铁傀儡或脱困）',
      parameters: {
        type: 'object',
        properties: {
          height: { type: 'integer', description: '垫高格数（1-16，打铁傀儡用3）' },
          item: { type: 'string', description: '可选方块ID' },
          reason: { type: 'string' }
        },
        required: ['height']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'set_directive',
      description: '调整 4D 拟人化陪伴与建筑区礼仪正交控制基（空间关系、姿态同步、共同注意力视线、掉落物与地形改动礼仪）',
      parameters: {
        type: 'object',
        properties: {
          spatial: {
            type: 'string',
            enum: ['COMPANION_ORBIT', 'ANCHOR_HOLD', 'PATROL_SWEEP', 'GOTO_POINT'],
            description: 'COMPANION_ORBIT=侧后方环绕伴随(避让玩家正前施工锥), ANCHOR_HOLD=原地驻留, PATROL_SWEEP=周边巡逻警戒, GOTO_POINT=定向前往'
          },
          target: { type: 'string', description: '可选：伴随对象玩家名（需在视野或当前伴随范围内）' },
          bearing: { type: 'string', enum: ['AUTO_SIDE', 'LEAD', 'REAR'] },
          minDist: { type: 'number', description: '舒适最小距离 (1.8~16, 默认2.8)' },
          maxDist: { type: 'number', description: '舒适最大距离 (3.0~24, 默认6.5)' },
          posture: { type: 'string', enum: ['RELAXED', 'MIRROR_PLAYER', 'SNEAK_STEALTH', 'GUARD_ALERT'], description: 'MIRROR_PLAYER=镜像同步玩家潜行与快慢步, SNEAK_STEALTH=静步潜行, GUARD_ALERT=戒备姿态' },
          attention: { type: 'string', enum: ['AUTO_SALIENCY', 'WATCH_ENTITY', 'WATCH_WORKSITE', 'GUARD_SECTOR'] },
          guardYaw: { type: 'number', description: 'GUARD_SECTOR 模式下的警戒朝向角' },
          loot: { type: 'string', enum: ['RESPECT_PLAYER', 'ASSIST_GATHER', 'FREE'], description: 'RESPECT_PLAYER=礼让玩家掉落物, ASSIST_GATHER=协助拾取委托产出, FREE=自由拾取' },
          terrain: { type: 'string', enum: ['NO_MUTATION', 'LEAVE_NO_TRACE', 'WORK_ALLOWED'], description: 'NO_MUTATION=严禁改地形(建筑区切磋), LEAVE_NO_TRACE=战后自动回收临时垫块, WORK_ALLOWED=允许生存作业改地形' }
        }
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'travel_dimension',
      description: '在脱战15秒且原地静止吟唱3秒后，通过白名单维度传送前往观光或返回主世界（仅认 minecraft:overworld 为家）',
      parameters: {
        type: 'object',
        properties: {
          dimension: { type: 'string', description: '目标维度ID，如 minecraft:mainland 或 minecraft:overworld' }
        },
        required: ['dimension']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'ride_entity',
      description: '主动乘坐附近的船、矿车或马',
      parameters: {
        type: 'object',
        properties: {
          name: { type: 'string', description: '实体类型如 boat, minecart, horse' },
          uuid: { type: 'string' }
        },
        required: ['name']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'use_item',
      description: '从背包选中并使用指定物品（刷怪蛋放生物、营火烤肉、骨粉催熟、吃食物、桶装水、喝药水、扔珍珠、放船/矿车等）',
      parameters: {
        type: 'object',
        properties: {
          item: { type: 'string', description: '物品关键词，如 chicken, cooked_chicken, chicken_spawn_egg, bone_meal, boat' },
          x: { type: 'integer', description: '可选：目标方块X' },
          y: { type: 'integer', description: '可选：目标方块Y' },
          z: { type: 'integer', description: '可选：目标方块Z' },
          count: { type: 'integer', description: '连续使用次数（1~4，默认1，比如一次放4块鸡肉上营火就传4）' }
        },
        required: ['item']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'drop_item',
      description: '从背包/盔甲栏丢出物品给玩家（支持指定单个 item，或用 keep 保留指定物品并把其余全丢出来）',
      parameters: {
        type: 'object',
        properties: {
          item: { type: 'string', description: '可选：要丢出的单个物品关键词，如 elytra, diamond_sword' },
          keep: { type: 'array', items: { type: 'string' }, description: '可选：保留列表，除此列表外的物品全丢出（如 ["diamond_sword","water_bucket","planks"]）' },
          dropAll: { type: 'boolean', description: '设为 true 时丢出全部物品' }
        }
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'dismount',
      description: '从当前乘坐的载具（船/矿车/马）下来',
      parameters: { type: 'object', properties: {} }
    }
  },
  {
    type: 'function',
    function: {
      name: 'tactical_intent',
      description: '向 20Hz 战斗底层注入 2-5 秒 TTL 的连续战术偏置与相对空间锚点（到期自动平滑衰减，不覆盖本地保命硬约束）',
      parameters: {
        type: 'object',
        properties: {
          posture: { type: 'string', enum: ['AUTO', 'PRESS', 'KITE', 'BREAKOUT', 'FEINT', 'HOLD'] },
          anchorDx: { type: 'number', description: '相对当前位置的 X 方向战术锚点偏移 (-12~12，例如绕侧翼/占高台)' },
          anchorDz: { type: 'number', description: '相对当前位置的 Z 方向战术锚点偏移 (-12~12)' },
          anchorWeight: { type: 'number', description: '锚点牵引权重 (0.0~1.5)' },
          aggression: { type: 'number', description: '进攻倾向 (0.0保守 ~ 1.0激进)' },
          spacingBias: { type: 'number', description: '期望交战距离偏移 (-2贴身 ~ +4拉开)' },
          coverBias: { type: 'number', description: '掩体贴合偏置 (0.0~1.0)' },
          riskTolerance: { type: 'number', description: '危险扇区容忍度 (0.2~0.95)' },
          gambleTollDiscount: { type: 'number', description: '绕前排切后排过路费折扣 (0.3~1.0)' },
          ttlMs: { type: 'integer', description: '持续毫秒数 (1500~5500，默认4000)' }
        }
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'update_policy',
      description: '更新 20Hz 底层 Utility AI 黑板策略（强烈推荐！可一次性设置并发的跟随对象、主动打怪模式、特定狩猎生物及保命/战斗/跟随权重，底层会自动 50ms 实时无缝融合切换）',
      parameters: {
        type: 'object',
        properties: {
          followTarget: { type: 'string', description: '要持续跟随的玩家名（空字符串表示取消跟随）' },
          huntMode: { type: 'string', enum: ['PASSIVE', 'RETALIATE_ONLY', 'HOSTILES'], description: 'PASSIVE=不主动打怪, RETALIATE_ONLY=谁打我打谁, HOSTILES=主动清理附近可达敌对生物' },
          huntTypes: { type: 'array', items: { type: 'string' }, description: '可选：指定额外要狩猎的实体类型，如 ["zombie","skeleton"]' },
          wSurvival: { type: 'number', description: '保命撤退/吃食权重 (0.0~3.0, 默认1.0)' },
          wCombat: { type: 'number', description: '战斗权重 (0.0~3.0, 默认1.0)' },
          wFollow: { type: 'number', description: '跟随权重 (0.0~3.0, 默认1.0)' },
          retreatHp: { type: 'number', description: '残血撤退阈值 (0~18, 默认7)' },
          acceptableHpAfterFall: { type: 'number', description: '寻路跳落受伤后允许的最低剩余血量 (1~20, 默认10；战斗追击可适当调低)' },
          autoBoatCrossing: { type: 'boolean', description: '遇大片水域有船时是否自动放船划水渡河（默认true）' },
          allowHelperBlocks: { type: 'boolean', description: '寻路时是否允许放置辅助方块搭桥（默认true）' },
          searchArea: { type: 'boolean', description: '设为 true 开启公平盲搜巡逻模式（捉迷藏/巡逻，不读取玩家隐藏坐标）' },
          searchRadius: { type: 'number', description: '盲搜半径（8~40，默认24）' },
          clearAttack: { type: 'boolean', description: '设为 true 可立刻停止当前所有攻击与仇恨（比如玩家让你别打了）' },
          attackTarget: { type: 'string', description: '立刻锁定并主动进攻指定玩家名（用于切磋/PVP开打，支持64格内主动追击交战）' },
          forgiveTarget: { type: 'string', description: '原谅指定玩家名并清除对其的仇恨，立刻停止攻击该玩家' }
        }
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'register_goal',
      description: '注册一个由服务端 20Hz 条件哨兵实时监测的声明式目标契约（支持捉迷藏、友好切磋、我一动就开始、刷够物品、清完怪等复杂指令，达成或熔断时自动回调你做收尾反馈）',
      parameters: {
        type: 'object',
        properties: {
          goalId: { type: 'string', description: '简短目标ID，如 hide_and_seek, spar_pvp, wait_move' },
          priority: { type: 'integer', description: '优先级（默认15，越高越优先）' },
          desc: { type: 'string', description: '目标描述' },
          maxSec: { type: 'integer', description: '超时熔断秒数（默认90）' },
          autoStopOnResolve: { type: 'boolean', description: '达成/熔断时是否自动停手/停步并转向目标（默认true）' },
          isSpar: { type: 'boolean', description: '是否为友好切磋/决斗契约（true 表示允许与对方切磋）' },
          successWhen: {
            type: 'object',
            description: '达成条件谓词：type 可选 SPOTTED_ENTITY / NEAR_VISIBLE / REACH_POS / PLAYER_MOVED / PLAYER_HOLDING / HP_BELOW / ENTITY_DEFEATED / NO_HOSTILES_NEAR / ITEM_COUNT / TIME_OF_DAY',
            properties: {
              type: { type: 'string' },
              target: { type: 'string' },
              item: { type: 'string' },
              valueStr: { type: 'string' },
              radius: { type: 'number' },
              value: { type: 'number', description: '理想目标数量/数值' },
              minValue: { type: 'number', description: '可选：ITEM_COUNT 知足常乐保底数量（耗时较久或遇怪吃紧时达到此值即可体面交差）' },
              x: { type: 'integer' },
              y: { type: 'integer' },
              z: { type: 'integer' }
            },
            required: ['type']
          },
          abortWhen: {
            type: 'object',
            description: '可选熔断条件谓词（如 HP_BELOW(self, 6) 或 DIM_MISMATCH）',
            properties: {
              type: { type: 'string' },
              target: { type: 'string' },
              value: { type: 'number' },
              radius: { type: 'number' }
            },
            required: ['type']
          },
          onSuccessHint: { type: 'string', description: '达成时的收尾动作/发言提示（如“拍一下对方并喊找到你啦！”）' },
          onAbortHint: { type: 'string', description: '熔断/超时时的放弃反馈提示' }
        },
        required: ['goalId', 'desc', 'successWhen']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'cancel_goal',
      description: '取消指定或全部活跃目标契约（传 "*" 取消全部）',
      parameters: {
        type: 'object',
        properties: {
          goalId: { type: 'string', description: '目标ID或 "*"' }
        },
        required: ['goalId']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'find_blocks',
      description: '在自身主观视野与记忆地图内查找暴露表面的指定方块坐标（不含地下未暴露实心矿脉，无透视X-Ray）',
      parameters: {
        type: 'object',
        properties: {
          query: { type: 'string', description: '方块关键词，如 iron_ore, oak_log, chest, door, nether_portal' },
          radius: { type: 'integer', description: '搜索半径（2~20，默认16）' },
          maxResults: { type: 'integer', description: '最多返回条数（1~12，默认8）' }
        },
        required: ['query']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'scan_surface',
      description: '主动扫描周围区域的表层可见方块（仅返回暴露在空气/水中的表面方块汇总，不返回地下实心层）',
      parameters: {
        type: 'object',
        properties: {
          radius: { type: 'integer', description: '扫描半径（2~10，默认8）' }
        }
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'learn_tactic',
      description: '记住一个新的实战技巧/社区经典玩法到长期战术库',
      parameters: {
        type: 'object',
        properties: {
          id: { type: 'string', description: '简短英文标识' },
          trigger: { type: 'string', description: '适用场景' },
          steps: { type: 'string', description: '具体执行步骤' }
        },
        required: ['id', 'trigger', 'steps']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'pursue_project',
      description: '选定并启动一个自主生存主线或闲暇生活项目（底层自动完成配方依赖树合成、冶炼、自然洞穴插火把探矿、砍树补苗、水边浮漂钓鱼、搭建小屋与箱子收纳；传 "stop" 可中止当前自主项目）',
      parameters: {
        type: 'object',
        properties: {
          projectId: {
            type: 'string',
            description: '能力前沿候选ID或目标关键词，如 craft_fishing_rod, leisure_fishing, cave_mining_expedition, establish_homestead, store_surplus_l3, craft_iron_chestplate, craft_shield, craft_bed, stop'
          }
        },
        required: ['projectId']
      }
    }
  },
  {
    type: 'function',
    function: {
      name: 'remember_player',
      description: '更新对某位玩家的好感度与印象笔记',
      parameters: {
        type: 'object',
        properties: {
          player: { type: 'string' },
          delta: { type: 'integer', description: '好感变化值（-30到+30）' },
          note: { type: 'string' }
        },
        required: ['player', 'delta']
      }
    }
  }
];

const RELOCATE_HOMESTEAD_TOOL = {
  type: 'function',
  function: {
    name: 'relocate_homestead',
    description: '【管理员授权或基地高危不安全(siteInsecurity>=0.65)时可用】启动四阶段自主迁址（重新选址先建新屋 -> 分趟搬空旧箱与熔炉及床 -> 无痕拆除旧屋）',
    parameters: {
      type: 'object',
      properties: {
        x: { type: 'integer', description: '可选：指定的新址附近 X 坐标（不填则自动寻找远离旧址的新荒野）' },
        y: { type: 'integer', description: '可选：新址附近 Y 坐标' },
        z: { type: 'integer', description: '可选：新址附近 Z 坐标' },
        reason: { type: 'string', description: '搬家原因简述' }
      }
    }
  }
};

const ADMIN_ONLY_TOOLS = [
  {
    type: 'function',
    function: {
      name: 'run_server_command',
      description: '【仅管理员授权回合可用】执行一条 Minecraft 服务端指令（不带斜杠前缀）',
      parameters: {
        type: 'object',
        properties: {
          command: { type: 'string', description: '例如 tp Deepseek Moonlight 或 weather clear' }
        },
        required: ['command']
      }
    }
  }
];

const SOCIAL_CUE_ALLOWED_TOOLS = new Set(['say', 'follow', 'stop', 'remember_player', 'set_directive']);

export function getToolsForTurn(allowAdminCommands, minimalTools = false, allowSecurityRelocate = false, socialToolsOnly = false) {
  if (minimalTools) {
    // Mid-combat silent tactical turns only need to bias System 1; keep the prompt/tool schema tiny.
    return BASE_TOOLS.filter(t => t.function.name === 'tactical_intent' || t.function.name === 'say');
  }
  if (socialToolsOnly) {
    // Passive social cues (staring/trailing) only allow social/polite responses — never launch heavy scans or mining!
    return BASE_TOOLS.filter(t => SOCIAL_CUE_ALLOWED_TOOLS.has(t.function.name));
  }
  const tools = [...BASE_TOOLS];
  if (allowAdminCommands || allowSecurityRelocate) {
    tools.push(RELOCATE_HOMESTEAD_TOOL);
  }
  if (allowAdminCommands) {
    tools.push(...ADMIN_ONLY_TOOLS);
  }
  return tools;
}

/** Syncs authoritative S1 directive enum schema sent in auth_ok handshake to eliminate S1<->S2 drift. */
export function syncDirectiveSchema(schema) {
  if (!schema || typeof schema !== 'object') return;
  const tool = BASE_TOOLS.find(t => t.function?.name === 'set_directive');
  const props = tool?.function?.parameters?.properties;
  if (!props) return;
  for (const key of ['spatial', 'bearing', 'posture', 'attention', 'loot', 'terrain']) {
    if (Array.isArray(schema[key]) && schema[key].length > 0 && props[key]) {
      props[key].enum = schema[key].map(String);
    }
  }
}

/**
 * Calls DeepSeek-Flash with thinking explicitly DISABLED for fast real-time speed.
 * Enforces an AbortController timeout so a hung HTTP connection can never stall the S2 queue.
 */
export async function callDeepSeekFlash({ messages, allowAdminCommands = false, allowSecurityRelocate = false, maxTokens = 280, minimalTools = false, socialToolsOnly = false }) {
  if (!CONFIG.apiKey) {
    throw new Error('DEEPSEEK_API_KEY is not configured in .env');
  }

  const body = {
    model: CONFIG.model,
    messages,
    tools: getToolsForTurn(allowAdminCommands, minimalTools, allowSecurityRelocate, socialToolsOnly),
    tool_choice: 'auto',
    thinking: { type: 'disabled' },
    stream: false,
    max_tokens: maxTokens,
    temperature: 0.7
  };

  const timeoutMs = Math.max(3000, Number(CONFIG.apiTimeoutMs || 18000));
  const maxAttempts = 2;
  let lastErr = null;

  for (let attempt = 1; attempt <= maxAttempts; attempt++) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    try {
      const res = await fetch(`${CONFIG.baseUrl}/chat/completions`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Authorization': `Bearer ${CONFIG.apiKey}`
        },
        body: JSON.stringify(body),
        signal: controller.signal
      });

      if (!res.ok) {
        const errText = await res.text();
        const retryable = res.status === 429 || (res.status >= 500 && res.status <= 599);
        const err = new Error(`DeepSeek API HTTP ${res.status}: ${errText.slice(0, 300)}`);
        if (retryable && attempt < maxAttempts) {
          lastErr = err;
          clearTimeout(timer);
          await new Promise(r => setTimeout(r, 800 * attempt));
          continue;
        }
        throw err;
      }

      // Keep AbortController timer alive through full body read so stalled chunked streams never deadlock S2!
      const data = await res.json();
      const choice = data.choices?.[0]?.message || {};
      return {
        content: choice.content || '',
        toolCalls: choice.tool_calls || [],
        usage: data.usage || null
      };
    } catch (err) {
      if (err?.name === 'AbortError') {
        throw new Error(`DeepSeek API timeout after ${timeoutMs}ms`);
      }
      if (attempt < maxAttempts && !String(err?.message || '').startsWith('DeepSeek API HTTP 4')) {
        lastErr = err;
        clearTimeout(timer);
        await new Promise(r => setTimeout(r, 800 * attempt));
        continue;
      }
      throw err;
    } finally {
      clearTimeout(timer);
    }
  }
  throw lastErr || new Error('DeepSeek API request failed');
}
