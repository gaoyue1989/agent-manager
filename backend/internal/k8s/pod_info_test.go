package k8s

import (
	"testing"

	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func TestPodToInfoMultiContainerNotReady(t *testing.T) {
	pod := corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{Name: "agent-0"},
		Status: corev1.PodStatus{
			Phase: corev1.PodRunning,
			Conditions: []corev1.PodCondition{
				{Type: corev1.PodReady, Status: corev1.ConditionFalse},
			},
			ContainerStatuses: []corev1.ContainerStatus{
				{Name: "sidecar", Ready: true, RestartCount: 0},
				{Name: "agent", Ready: false, RestartCount: 5},
			},
		},
	}
	info := podToInfo(pod)
	if info.Ready {
		t.Fatalf("expected Ready=false when agent container is not ready and PodReady=False")
	}
	if info.Restarts != 5 {
		t.Fatalf("expected Restarts=5, got %d", info.Restarts)
	}
}
