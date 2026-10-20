//TIP To <b>Run</b> code, press <shortcut actionId="Run"/> or
// click the <icon src="AllIcons.Actions.Execute"/> icon in the gutter.
public class Main {
    public static void main(String[] args) throws InterruptedException {
        Task task = new Task();
        int T = 8;
        int array[] = new int[100000];
        for (int i = 0; i < array.length - 1; i++) {
            array[i] = i;
        }
        Thread[] threads = new Thread[T];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                for (int j = 0; j < array.length; j++) {
                    task.sum(array[j]);
                }
            });
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        System.out.println(task.getsum());
    }
}


class Task {

    int sum = 0;

    public synchronized int sum(int value) {
        sum += value;
        return sum;
    }

    public int getsum() {
        return sum;
    }
}