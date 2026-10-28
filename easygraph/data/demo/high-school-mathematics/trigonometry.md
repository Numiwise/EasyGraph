# 高中数学 · 三角函数与解三角形

## 章节定位

三角函数是刻画周期变化现象的数学模型，是高中数学中连接代数与几何的桥梁，也是解析几何、概率统计、微积分的基础工具。本章上承函数与导数（三角函数是函数，下界最值、单调性、周期都可用导数研究），下启解三角形（余弦定理把三角形边长与夹角联系起来）与复数（复数指数形式统一表达三角函数）。本章由"任意角与弧度制"出发，建立三角函数的定义、图象与性质，再通过三角恒等变换化简，最后用正弦定理、余弦定理完成解三角形与实际测量问题。

## 一、任意角与弧度制

### 1.1 任意角与终边

**任意角**是由一条射线绕端点旋转形成的角，分正角、负角与零角。旋转方向规定为：逆时针为正，顺时针为负。**终边**是旋转后射线所在的位置，角的**始边**是旋转前的射线。**象限**把平面分为四个：象限一、象限二、象限三、象限四，所有角都可以写成

$$\alpha = k\pi + \alpha_0 \quad (k\in\mathbb{Z})$$

其中 $\alpha_0 \in [0, 2\pi)$ 为终边所在象限的对应角。

### 1.2 弧度制与角度制的换算

**弧度制**规定：等于弧长的圆周角为 $1$ 弧度。核心换算关系：

$$180^\circ = \pi\ \text{弧度}, \qquad 1^\circ = \dfrac{\pi}{180}\ \text{弧度}$$

弧度制的意义在于：弧长 $l = r|\alpha|$，扇形面积 $S = \dfrac{1}{2}r^2|\alpha|$，弧度是**无量纲**的，因此弧度制下三角函数的求导公式不需要额外的系数。

## 二、三角函数的定义与图象

### 2.1 三角函数的定义

设角 $\alpha$ 的终边与单位圆交于点 $P(x, y)$，则：

| 三角函数 | 定义 | 定义域 | 值域 |
|---|---|---|---|---|
| 正弦函数 | $y = \sin\alpha$ | $\mathbb{R}$ | $[-1, 1]$ |
| 余弦函数 | $y = \cos\alpha$ | $\mathbb{R}$ | $[-1, 1]$ |
| 正切函数 | $y = \tan\alpha$ | $\mathbb{R}\setminus\{k\pi+\dfrac{\pi}{2}\}$ | $\mathbb{R}$ |

正切函数在 $\alpha = \dfrac{\pi}{2}+k\pi$ 处无定义，因为此时终边为 $y$ 轴，点 $P$ 的横坐标为零。

### 2.2 同角三角函数关系与诱导公式

**同角三角函数关系**（$\alpha$ 为任意角）：

$$\sin^2\alpha + \cos^2\alpha = 1, \qquad \tan\alpha = \dfrac{\sin\alpha}{\cos\alpha}$$

**诱导公式**把任意角化归到锐角 $\dfrac{\pi}{2}$ 以内：

$$\sin(\pi-\alpha) = \sin\alpha, \qquad \cos(\pi-\alpha) = -\cos\alpha, \qquad \tan(\pi-\alpha) = -\tan\alpha$$

$$\sin(\alpha+\pi) = -\sin\alpha, \qquad \cos(\alpha+\pi) = -\cos\alpha, \qquad \tan(\alpha+\pi) = \tan\alpha$$

$$\sin(-\alpha) = -\sin\alpha, \qquad \cos(-\alpha) = \cos\alpha, \qquad \tan(-\alpha) = -\tan\alpha$$

**诱导公式**的统一记忆法是"奇变偶不变，符号看象限"：函数名中正弦、余弦不变，正切变。

### 2.3 三角函数的图象

$y = \sin x$ 是**最简正弦曲线**，关键几何量：

- 五点：$(0,0)$、$\left(\dfrac{\pi}{2},1\right)$、$(\pi,0)$、$\left(\dfrac{3\pi}{2},-1\right)$、$(2\pi,0)$
- 最小正周期 $T = 2\pi$，振幅 $1$，对称中心 $(k\pi, 0)$，对称轴 $x = \dfrac{\pi}{2}+k\pi$
- 递增区间 $\left[-\dfrac{\pi}{2}+2k\pi,\ \dfrac{\pi}{2}+2k\pi\right]$，递减区间 $\left[\dfrac{\pi}{2}+2k\pi,\ \dfrac{3\pi}{2}+2k\pi\right]$

由 $y = \sin x$ 通过变换可得：

$$y = A\sin(\omega x + \varphi), \qquad y = A\cos(\omega x + \varphi), \qquad y = A\tan(\omega x + \varphi)$$

其中 $A$ 决定振幅与图象伸缩，$\omega$ 决定周期 $T = \dfrac{2\pi}{|\omega|}$，$\varphi$ 决定图象的左右平移（初相）。

## 三、三角函数的性质

### 3.1 周期性

若存在 $T > 0$ 使得对定义域内任意 $x$ 都有 $f(x+T) = f(x)$，则称 $f(x)$ 是**周期函数**，$T$ 是它的周期，其中最小的正周期称为**最小正周期**。

- 正弦函数与余弦函数的最小正周期都是 $2\pi$
- 正切函数的最小正周期是 $\pi$
- $y = A\sin(\omega x + \varphi)$ 的最小正周期是 $\dfrac{2\pi}{|\omega|}$
- 若 $f(x)$ 的最小正周期为 $T$，则 $f(\omega x)$ 的最小正周期是 $\dfrac{T}{|\omega|}$

### 3.2 单调性与最值

$y = \sin x$ 在 $\left[-\dfrac{\pi}{2}+2k\pi,\ \dfrac{\pi}{2}+2k\pi\right]$ 上单调递增，最大值为 $1$；在 $\left[\dfrac{\pi}{2}+2k\pi,\ \dfrac{3\pi}{2}+2k\pi\right]$ 上单调递减，最小值为 $-1$。

$y = \cos x$ 在 $[2k\pi,\ \pi+2k\pi]$ 上单调递减，最大值为 $1$；在 $[\pi+2k\pi,\ 2\pi+2k\pi]$ 上单调递增，最小值为 $-1$。

$y = \tan x$ 在每个区间 $\left(-\dfrac{\pi}{2}+k\pi,\ \dfrac{\pi}{2}+k\pi\right)$ 上单调递增，无最值。

### 3.3 奇偶性与对称性

- 正弦函数是奇函数，图象关于原点对称；余弦函数是偶函数，图象关于 $y$ 轴对称；正切函数是奇函数
- $y = A\sin(\omega x + \varphi)$ 与 $y = A\cos(\omega x + \varphi)$ 的对称轴都是 $x = \dfrac{k\pi - \varphi}{\omega}$，对称中心都是 $\left(\dfrac{k\pi-\varphi}{\omega}, 0\right)$

**图象的对称性**是解三角方程与证明恒等式的重要工具：当 $\omega x_1 + \varphi + \omega x_2 + \varphi = k\pi$ 时，两点对应的函数值互为相反数或相等。

## 四、三角恒等变换

### 4.1 两角和差公式

$$\sin(\alpha\pm\beta) = \sin\alpha\cos\beta \pm \cos\alpha\sin\beta$$

$$\cos(\alpha\pm\beta) = \cos\alpha\cos\beta \mp \sin\alpha\sin\beta$$

$$\tan(\alpha\pm\beta) = \dfrac{\tan\alpha\pm\tan\beta}{1\mp\tan\alpha\tan\beta}$$

**两角和差公式**是**三角恒等变换**的出发点，它把"角的多倍"转化为"角的拆分"。

### 4.2 倍角公式与降幂公式

倍角公式是**两角和差公式**在 $\beta = \alpha$ 时的特例：

$$\sin 2\alpha = 2\sin\alpha\cos\alpha, \qquad \cos 2\alpha = \cos^2\alpha - \sin^2\alpha = 2\cos^2\alpha - 1 = 1 - 2\sin^2\alpha$$

$$\tan 2\alpha = \dfrac{2\tan\alpha}{1-\tan^2\alpha}$$

**降幂公式**是倍角公式的逆向使用：

$$\sin^2\alpha = \dfrac{1-\cos 2\alpha}{2}, \qquad \cos^2\alpha = \dfrac{1+\cos 2\alpha}{2}$$

### 4.3 辅助角公式与万能公式

把 $a\sin x + b\cos x$ 化为单一三角函数的方法叫**辅助角公式**：

$$a\sin x + b\cos x = \sqrt{a^2+b^2}\sin(x+\varphi), \qquad \tan\varphi = \dfrac{b}{a}$$

**万能公式**用 $\tan\alpha$ 表示其余三角函数：

$$\sin\alpha = \dfrac{\tan\alpha}{\sqrt{1+\tan^2\alpha}}, \qquad \cos\alpha = \dfrac{1}{\sqrt{1+\tan^2\alpha}}$$

### 4.4 积化和差与和差化积

$$\sin x\sin y = \dfrac{1}{2}\left[\cos(x-y)-\cos(x+y)\right], \qquad \cos x\cos y = \dfrac{1}{2}\left[\cos(x-y)+\cos(x+y)\right]$$

$$\sin x\cos y = \dfrac{1}{2}\left[\sin(x+y)+\sin(x-y)\right]$$

## 五、解三角形

### 5.1 正弦定理

**正弦定理**：在 $\triangle ABC$ 中，边 $a,b,c$ 分别对角 $A,B,C$：

$$\dfrac{a}{\sin A} = \dfrac{b}{\sin B} = \dfrac{c}{\sin C} = 2R$$

其中 $R$ 是 $\triangle ABC$ 的外接圆半径。**正弦定理**给出了"边与对角"的正弦之比，是**边角互化**的工具，可用来解已知两角一边的三角形（** AAS**）或已知一角一边及另一角对边的三角形（**SSA**，解的个数可能为一或两个）。

### 5.2 余弦定理

**余弦定理**：在 $\triangle ABC$ 中：

$$a^2 = b^2 + c^2 - 2bc\cos A, \qquad b^2 = c^2 + a^2 - 2ca\cos B, \qquad c^2 = a^2 + b^2 - 2ab\cos C$$

**余弦定理**是**勾股定理**的推广（当 $C = 90^\circ$ 时退化为勾股定理），它把"边长"与"夹角"联系起来。**余弦定理**与**正弦定理**关系密切：

$$\cos A = \dfrac{b^2+c^2-a^2}{2bc}$$

由**余弦定理**可得：$a^2 - b^2$ 与 $\cos A - \cos B$ 同号（当 $b,c$ 不相等时比较两角大小）。

### 5.3 三角形面积公式与解三角形的类型

面积公式：

$$S = \dfrac{1}{2}bc\sin A, \qquad S = \dfrac{1}{2}ab\sin C, \qquad S = \dfrac{abc}{4R}$$

| 已知条件 | 类型 | 解的个数 |
|---|---|---|
| 一边及两角 | ASA | 唯一 |
| 两边及夹角 | SAS | 唯一 |
| 三边 | SSS | 唯一 |
| 两边及其中一边的对角 | SSA | 一或两个 |
| 一边及其余两角 | AAS | 唯一 |

**解三角形**的一般思路：已知条件 → 选用**正弦定理**或**余弦定理** → 求边 → 再用**正弦定理**求其余角 → 用**余弦定理**检验。

### 5.4 实际测量问题

测量河宽、山高、两点距离等实际问题的通用模型：先建立直角三角形，标出已知角与未知边，再用**正弦定理**或**余弦定理**求解。

## 本章小结

- **三角函数**是研究周期变化的模型，**弧度制**让弧长、扇形面积与角统一，**诱导公式**把任意角化归为锐角。
- **最简正弦曲线**的五点、对称轴与对称中心是解三角方程和作图的依据；**最小正周期**、单调区间、最值是三角函数性质的核心结论。
- **两角和差公式**是**三角恒等变换**的枢纽，**倍角公式**是它的特例，**降幂公式**与**积化和差公式**是逆用。
- **正弦定理**与**余弦定理**共同构成解三角形的两大工具，**余弦定理**是**勾股定理**的推广。
- **数形结合**贯穿全章：图象的对称性与单调性把"解方程"化为"找交点"。

## 思考题

1. 求函数 $y = 2\sin\left(2x+\dfrac{\pi}{3}\right)$ 的最小正周期、单调递增区间与最大值，说明变换 $y=\sin x \to y=2\sin(2x+\frac{\pi}{3})$ 中各参数的作用。
2. 证明 $\sin\alpha\cos\beta + \cos\alpha\sin\beta = \sin(\alpha+\beta)$，并说明**两角和差公式**与**诱导公式**的推导关系。
3. 在 $\triangle ABC$ 中，$a = 3$，$b = 4$，$C = 60^\circ$，求边 $c$、角 $A$ 的余弦值以及三角形面积，并指出这里使用了哪些定理。
4. 已知 $y = A\sin(\omega x + \varphi)$ 的图象经过点 $\left(0, 1\right)$，相邻两个最高点的横坐标之差为 $\pi$，且在 $x = \dfrac{\pi}{6}$ 处取最大值 $2$，求 $A$、$\omega$、$\varphi$。
