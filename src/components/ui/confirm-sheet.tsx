import { Ionicons } from '@expo/vector-icons';
import { Modal, Pressable, StyleSheet } from 'react-native';
import { Spinner, Text, XStack, YStack } from 'tamagui';

import { usePalette } from '@/hooks/use-palette';

/**
 * 主题化的二次确认面板。
 *
 * 为什么不用 `Alert.alert`：系统弹窗是黑底白字的 Android 原生样式，和 App 的
 * 卡片/圆角/主题色完全不搭，同一句「从歌单移除」在两个界面里像两个产品。
 * 这里沿用 `PlaylistRemoveSheet` / `PlaylistPickSheet` 的做法：
 * 原生 Modal + 固定结构 + 主题色，销毁性操作保持红色强调。
 */
export function ConfirmSheet({
  open,
  onOpenChange,
  title,
  message,
  confirmLabel = '确定',
  cancelLabel = '取消',
  destructive = false,
  busy = false,
  onConfirm,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  title: string;
  message: string;
  confirmLabel?: string;
  cancelLabel?: string;
  /** true 时确认按钮用危险色（删除/移除这类不可撤销操作）。 */
  destructive?: boolean;
  busy?: boolean;
  onConfirm: () => void;
}) {
  const palette = usePalette();

  return (
    <Modal
      visible={open}
      transparent
      statusBarTranslucent
      navigationBarTranslucent
      animationType="fade"
      onRequestClose={() => (busy ? undefined : onOpenChange(false))}>
      <Pressable style={styles.overlay} onPress={() => (busy ? undefined : onOpenChange(false))}>
        <Pressable
          style={[styles.panel, { backgroundColor: palette.card }]}
          onPress={(event) => event.stopPropagation()}>
          <YStack gap={10} padding={20}>
            <XStack alignItems="center" gap={10}>
              <XStack
                width={38}
                height={38}
                borderRadius={19}
                alignItems="center"
                justifyContent="center"
                backgroundColor={destructive ? palette.dangerSoft : palette.cardAlt}>
                <Ionicons
                  name={destructive ? 'trash-outline' : 'help-circle-outline'}
                  size={19}
                  color={destructive ? palette.danger : palette.text}
                />
              </XStack>
              <Text flex={1} color={palette.text} fontSize={16.5} fontWeight="700">
                {title}
              </Text>
            </XStack>

            <Text color={palette.textSecondary} fontSize={13} lineHeight={20}>
              {message}
            </Text>

            <XStack gap={10} paddingTop={4}>
              <XStack
                flex={1}
                height={44}
                alignItems="center"
                justifyContent="center"
                borderRadius={22}
                backgroundColor={palette.cardAlt}
                opacity={busy ? 0.5 : 1}
                transition="quickest"
                pressStyle={{ opacity: 0.7 }}
                onPress={() => {
                  if (!busy) {
                    onOpenChange(false);
                  }
                }}>
                <Text color={palette.textSecondary} fontSize={14.5} fontWeight="600">
                  {cancelLabel}
                </Text>
              </XStack>

              <XStack
                flex={1}
                height={44}
                alignItems="center"
                justifyContent="center"
                gap={6}
                borderRadius={22}
                backgroundColor={destructive ? palette.dangerSoft : palette.accent}
                opacity={busy ? 0.6 : 1}
                transition="quickest"
                pressStyle={{ opacity: 0.75 }}
                onPress={() => {
                  if (!busy) {
                    onConfirm();
                  }
                }}>
                {busy ? <Spinner size="small" color={destructive ? palette.danger : palette.onAccent} /> : null}
                <Text
                  color={destructive ? palette.danger : palette.onAccent}
                  fontSize={14.5}
                  fontWeight="700">
                  {confirmLabel}
                </Text>
              </XStack>
            </XStack>
          </YStack>
        </Pressable>
      </Pressable>
    </Modal>
  );
}

const styles = StyleSheet.create({
  overlay: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: 28,
    backgroundColor: 'rgba(0,0,0,0.45)',
  },
  panel: {
    width: '100%',
    maxWidth: 420,
    borderRadius: 22,
    overflow: 'hidden',
  },
});
