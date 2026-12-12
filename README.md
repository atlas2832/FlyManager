# FlyManager

mayfly競合を解決するmod
Forge 1.20.1 

`Abilities.mayfly`への書き込みをバイトコードで横取りし、modごとにカウントし OR で判定するように
コマンドでmayfly状況の確認、mayflyの強制ができる

## コマンド

```
/flymanager status [targets]
/flymanager override <true|false|disabled> [targets]
```
overrideは権限レベル2要求
`disabled` は強制をやめて通常のOR判定に戻す（他modが許可していれば飛べる）
override状態はワールドフォルダの `flymanager-overrides.json` に保存される

## 設定

`config/flymanager-common.toml`

- `logEnabled` default: `false`
- `preventForcedDrop` default: `true` : 飛行中にmodが `flying=false` を書いても他modがmayflyを許可しているならキャンセルすることで、装備付け替え時に落下するのを防止する

## ライセンス

MIT
