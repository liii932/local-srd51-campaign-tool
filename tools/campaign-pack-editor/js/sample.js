// Original, optional starting example. No file-system reads are needed on first launch.
globalThis.packSample = {
  format: 2, name: '雾港的钟声', openingScene: 'pier',
  nodes: [
    {key: 'town', name: '白桦镇'}, {key: 'harbor', name: '雾港'},
    {key: 'island', name: '回音岛'}, {key: 'quarry', name: '旧采石场'}
  ],
  links: [{from: 'town', to: 'harbor'}, {from: 'harbor', to: 'island'}, {from: 'town', to: 'quarry'}],
  scenes: [
    {key: 'pier', node: 'harbor', name: '潮汐栈桥', width: 14, height: 10,
      observationCells: [
        {x: 3, y: 2, hideAllowed: true, blocksSight: false, cover: 'NONE'},
        {x: 4, y: 2, hideAllowed: true, blocksSight: false, cover: 'NONE'},
        {x: 8, y: 2, hideAllowed: false, blocksSight: true, cover: 'TOTAL'},
        {x: 8, y: 3, hideAllowed: false, blocksSight: true, cover: 'TOTAL'},
        {x: 7, y: 6, hideAllowed: false, blocksSight: false, cover: 'HALF'},
        {x: 7, y: 7, hideAllowed: false, blocksSight: false, cover: 'HALF'},
        {x: 10, y: 7, hideAllowed: true, blocksSight: false, cover: 'NONE'},
        {x: 11, y: 7, hideAllowed: true, blocksSight: false, cover: 'NONE'}
      ], withdrawalCell: {x: 12, y: 4}},
    {key: 'tower', node: 'island', name: '孤岛钟楼', width: 9, height: 8, withdrawalCell: {x: 4, y: 7}},
    {key: 'pit', node: 'quarry', name: '石窟入口', width: 12, height: 9}
  ],
  characters: [
    {name: '艾琳', classKey: 'wizard', backgroundKey: 'acolyte', scene: 'pier', x: 2, y: 4},
    {name: '洛安', classKey: 'fighter', backgroundKey: 'custom_artisan', scene: 'pier', x: 4, y: 4},
    {name: '维尔', classKey: 'rogue', backgroundKey: 'custom_artisan', scene: 'pier', x: 3, y: 5},
    {name: '芙蕾', classKey: 'cleric', backgroundKey: 'acolyte', scene: 'pier', x: 2, y: 6}
  ],
  monsters: [
    {name: '灰背狼', ruleKey: 'monster.wolf', scene: 'pier', x: 9, y: 5},
    {name: '赤牙狼', ruleKey: 'monster.wolf', scene: 'pier', x: 10, y: 3},
    {name: '巡夜地精', ruleKey: 'monster.goblin', scene: 'pier', x: 11, y: 6},
    {name: '守钟骷髅', ruleKey: 'monster.skeleton', scene: 'tower', x: 4, y: 2}
  ]
};
