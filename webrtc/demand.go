package webrtcmirror

// SubscriberDemand reports current subscribers for one canonical feed and
// quality profile. It intentionally contains counts only, not peer identities.
type SubscriberDemand struct {
	Feed        string  `json:"id"`
	Profile     Profile `json:"profile"`
	Subscribers int     `json:"subscribers"`
	Level31Only bool    `json:"level31_only,omitempty"`
}

// DemandSnapshot returns a fresh, canonical-order snapshot of subscriptions.
// Zero-count entries are included so a producer can make demand-driven choices.
func (b *Broker) DemandSnapshot() []SubscriberDemand {
	return b.demandSnapshot(nil)
}

// CaptureDemandSnapshot pairs driver rows with the exact consent the producer
// can use. A pending or retiring subscriber from an older consent cannot start
// capture after a revoke and new consent.
func (s *Server) CaptureDemandSnapshot() ([]SubscriberDemand, *DriverGrant) {
	s.gate.mu.RLock()
	defer s.gate.mu.RUnlock()
	if !s.gate.sharingLocked() {
		return s.broker.demandSnapshot(&DriverGrant{}), nil
	}
	grant := s.gate.current
	return s.broker.demandSnapshot(&grant), &grant
}

func (b *Broker) demandSnapshot(driverGrant *DriverGrant) []SubscriberDemand {
	b.mu.Lock()
	defer b.mu.Unlock()
	result := make([]SubscriberDemand, 0, len(canonicalFeedIDs)*2)
	for _, feed := range canonicalFeedIDs {
		for _, profile := range [...]Profile{Primary, Secondary} {
			count := 0
			limited := false
			for _, sub := range b.subs[feed] {
				if sub.profile != profile || sub.closed {
					continue
				}
				if feed != "driver" || driverGrant == nil || sub.grant == *driverGrant {
					count++
					limited = limited || sub.level31Only
				}
			}
			result = append(result, SubscriberDemand{Feed: feed, Profile: profile, Subscribers: count, Level31Only: limited})
		}
	}
	return result
}
