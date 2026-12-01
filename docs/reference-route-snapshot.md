# 参考路线快照

假设用户把[合成示例](../demo/demo-hike.gpx)导入个人路线库，出发时选它作为参考，途中绕开一段路线。回家后用户为下次徒步修改计划，甚至删除旧路线。打开这次活动时，用户仍应能看到当时计划走哪里、实际走了哪里。

## 保存时机和数据关系

- **计划路线**保存在个人路线库。修改路线会更新版本，记录请求携带所选路线及其版本。代码见 [PersonalRouteRepository](../android-app/app/src/main/java/com/example/shanji/dev/data/PersonalRouteRepository.kt)。
- **出发参考**在首个有效定位到来时写入。会话和当时的 GPX 内容在数据库事务内一起保存。所选版本已变更或被删除时，旧的引用请求会失败，防止记录绑到另一条路线。代码见 [ActiveSessionRepository](../android-app/app/src/main/java/com/example/shanji/dev/data/ActiveSessionRepository.kt) 和 [RecordingLocationService](../android-app/app/src/main/java/com/example/shanji/dev/recording/RecordingLocationService.kt)。
- **实际轨迹**来自定位采样。活动详情把实际轨迹和存储的出发参考作为独立内容读取和导出。历史活动缺少可靠的参考信息时，保留未知状态。代码见 [活动详情](../android-app/app/src/main/java/com/example/shanji/dev/ui/ImportLibrary.kt) 和 [参考状态](../android-app/app/src/main/java/com/example/shanji/dev/ui/ActivityReferenceSnapshot.kt)。

快照会额外占用一份 GPX 的本地空间，换来回看和导出时独立复现原始参考的能力。路线库可以继续维护下一次出发的计划。

## 对应测试

- [RecordingRouteReferenceTest](../android-app/app/src/test/java/com/example/shanji/dev/recording/RecordingRouteReferenceTest.kt) 用合成的定位回调覆盖成功绑定，以及等待定位期间路线被修改或删除的情况。
- [PersonalRouteRepositoryTest](../android-app/app/src/test/java/com/example/shanji/dev/data/PersonalRouteRepositoryTest.kt) 验证仓库编辑、删除路线并重开数据库时，原快照仍可读取。
- [ReferenceRecoveryContinuityTest](../android-app/app/src/test/java/com/example/shanji/dev/data/ReferenceRecoveryContinuityTest.kt) 覆盖记录中断、路线删除后重新打开活动的场景。
- [ReferenceSnapshotExportRoundTripTest](../android-app/app/src/test/java/com/example/shanji/dev/ui/ReferenceSnapshotExportRoundTripTest.kt) 验证删除当前路线后，历史参考仍可导出和重新导入。该用例在公开版通过。
