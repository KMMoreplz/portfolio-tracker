const channelName = 'pt:broker-connections-changed'

export const brokerSnapshotAvailable = (state: string) => state === 'ACTIVE' || state === 'SNAPSHOT_ONLY'

/** A notification only: each tab must re-read its own authorised state from the server. */
export function brokerConnectionsChanged() {
  const channel = new BroadcastChannel(channelName)
  channel.postMessage(null)
  channel.close()
}

export function onBrokerConnectionsChanged(refresh: () => void) {
  const channel = new BroadcastChannel(channelName)
  channel.addEventListener('message', refresh)
  window.addEventListener('focus', refresh)
  return () => {
    channel.close()
    window.removeEventListener('focus', refresh)
  }
}
