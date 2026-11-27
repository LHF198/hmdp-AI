<template>
  <div class="blog-edit-page">
    <!-- 顶部导航 Teleport 到 body：
         1. layout.css 给 #app 加了 backdrop-filter，会成为 fixed 定位的包含块，
            导致 header 宽度/位置与卡片错位；Teleport 后相对视口定位
         2. 改用 blog-edit-header 类名，避免与 layout.css 的全局 .header 规则耦合 -->
    <Teleport to="body">
      <div class="blog-edit-header">
        <div class="header-cancel-btn" @click="goBack">取消</div>
        <div class="header-title">发笔记<el-icon :size="16"><InfoFilled /></el-icon></div>
        <div class="header-commit-btn" @click="submitBlog">{{ submitting ? '发布中...' : '发布' }}</div>
      </div>
    </Teleport>

    <div class="page-wrapper">
      <div class="content-card upload-box">
        <div class="section-header">
          <div>
            <div class="section-title">图集素材</div>
            <div class="section-subtitle">点击下方上传旅拍或探店照片</div>
          </div>
          <div class="section-pill" v-if="fileList.length">{{ fileList.length }} 张</div>
        </div>
        <input
          type="file"
          accept="image/*"
          multiple
          @change="fileSelected"
          name="file"
          ref="fileInput"
          class="file-input-hidden"
        />
        <div class="upload-btn" @click="openFileDialog">
          <el-icon :size="24"><Camera /></el-icon>
          <div class="upload-tip">{{ uploading ? '上传中...' : '上传照片' }}</div>
        </div>
        <div class="pic-list">
          <div class="pic-box" v-for="(f, i) in fileList" :key="i">
            <img :src="f" alt="" />
            <el-icon @click="deletePic(i)"><Close /></el-icon>
          </div>
        </div>
      </div>

      <div class="content-card blog-title">
        <label class="section-title" for="blog-title-input">笔记标题</label>
        <input id="blog-title-input" v-model="params.title" type="text" placeholder="填写标题更容易上首页哦~" />
      </div>

      <div class="content-card blog-content">
        <label class="section-title" for="blog-content-input">正文内容</label>
        <textarea
          id="blog-content-input"
          v-model="params.content"
          placeholder="最近打卡了什么地方，有什么新奇体验呢？"
        ></textarea>
      </div>

      <div class="content-card blog-shop-card" @click="showDialog = true">
        <div class="blog-shop">
          <div class="shop-left">关联商户</div>
          <div v-if="selectedShop.name">{{ selectedShop.name }}</div>
          <div v-else>去选择&nbsp;<el-icon :size="14"><ArrowRight /></el-icon></div>
        </div>
      </div>
    </div>

    <div class="mask" v-show="showDialog" @click="showDialog = false"></div>

    <transition name="el-zoom-in-bottom">
      <div class="shop-dialog" v-show="showDialog">
        <div class="blog-shop">
          <div class="shop-left">关联商户</div>
        </div>
        <div class="search-bar">
          <div class="city-select">
            <el-dropdown trigger="click" @command="selectCity">
              <span class="el-dropdown-link city-dropdown">
                {{ city }} <el-icon :size="12"><ArrowDown /></el-icon>
              </span>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-for="c in cities" :key="c" :command="c">{{ c }}</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
          <div class="search-input">
            <el-icon :size="16" @click="queryShops"><Search /></el-icon>
            <input v-model="shopName" type="text" placeholder="搜索商户名称" @keyup.enter="queryShops" />
          </div>
        </div>
        <div class="shop-list">
          <div v-for="s in shops" :key="s.id" class="shop-item" @click="selectShop(s)">
            <div class="shop-name">{{ s.name }}</div>
            <div>{{ s.area }}</div>
          </div>
        </div>
      </div>
    </transition>

    <AiLauncher />
  </div>
</template>

<script setup>
// 笔记发布/编辑页：图文上传、正文编辑、选择关联店铺与城市，发布后跳转笔记详情
// （旧 MPA 页面 blog-edit.html 的 SPA 迁移版）
import { ref, watch, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { blogApi } from '@/api/blog'
import { shopApi } from '@/api/shop'
import { userApi } from '@/api/user'
import { useCityStore } from '@/stores/city'
import AiLauncher from '@/components/AiLauncher.vue'
// 副作用导入：cities.js 以 ES 模块形式导出全国省→市数据
import { CITY_DATA } from '@/utils/cities'

const router = useRouter()
const cityStore = useCityStore()

const fileList = ref([])
const params = ref({})
const showDialog = ref(false)
const shops = ref([])
const shopName = ref('')
const selectedShop = ref({})
const city = ref('杭州')
const cities = ref([])
const fileInput = ref(null)
const uploading = ref(false)
const submitting = ref(false)
let shopSearchTimer = null

onMounted(() => {
  // 读取主页选择的城市
  const c = cityStore.city
  if (c && c !== '全部') {
    city.value = c
  }
  // 加载完整城市列表（全国省→市数据，去掉省维度后平铺）
  cities.value = CITY_DATA.reduce((acc, p) => acc.concat(p.cities), [])
  checkLogin()
  queryShops()
})

onBeforeUnmount(() => {
  if (shopSearchTimer) {
    clearTimeout(shopSearchTimer)
    shopSearchTimer = null
  }
})

watch(shopName, () => {
  if (shopSearchTimer) clearTimeout(shopSearchTimer)
  shopSearchTimer = setTimeout(() => {
    queryShops()
  }, 300)
})

function selectCity(c) {
  city.value = c
  queryShops()
}

function queryShops() {
  shopApi
    .ofName({ name: shopName.value, city: city.value })
    .then(({ data }) => (shops.value = data))
    .catch((err) => ElMessage.error(err))
}

function selectShop(s) {
  selectedShop.value = s
  showDialog.value = false
}

function submitBlog() {
  if (submitting.value) return
  const title = (params.value.title || '').trim()
  const content = (params.value.content || '').trim()
  if (fileList.value.length === 0) {
    ElMessage.warning('请至少上传一张探店照片')
    return
  }
  if (!title) {
    ElMessage.warning('请填写笔记标题')
    return
  }
  if (!content) {
    ElMessage.warning('请填写正文内容')
    return
  }
  if (!selectedShop.value.id) {
    ElMessage.warning('请选择关联商户')
    showDialog.value = true
    return
  }
  submitting.value = true
  const data = { ...params.value, title, content }
  data.images = fileList.value.join(',')
  data.shopId = selectedShop.value.id
  blogApi
    .publish(data)
    .then(() => {
      ElMessage.success('发布成功')
      router.push('/profile')
    })
    .catch((err) => ElMessage.error(err))
    .finally(() => {
      submitting.value = false
    })
}

function openFileDialog() {
  if (uploading.value) return
  fileInput.value.click()
}

async function fileSelected() {
  const files = Array.from(fileInput.value.files || [])
  if (!files.length) return
  uploading.value = true
  try {
    for (const file of files) {
      const { data } = await blogApi.upload(file)
      fileList.value.push('/imgs' + data)
    }
  } catch (err) {
    ElMessage.error(err)
  } finally {
    uploading.value = false
    if (fileInput.value) {
      fileInput.value.value = ''
    }
  }
}

function deletePic(i) {
  blogApi
    .deleteImage(fileList.value[i])
    .then(() => fileList.value.splice(i, 1))
    .catch((err) => ElMessage.error(err))
}

function checkLogin() {
  const token = sessionStorage.getItem('token')
  if (!token) {
    router.replace('/login')
    return
  }
  userApi
    .me()
    .then(() => {})
    .catch((err) => {
      ElMessage.error(err)
      setTimeout(() => router.replace('/login'), 200)
    })
}

function goBack() {
  const hasDraft =
    !!(params.value.title || '').trim() ||
    !!(params.value.content || '').trim() ||
    fileList.value.length > 0
  if (!hasDraft) {
    router.back()
    return
  }
  ElMessageBox.confirm('当前有未发布的图文内容，确定放弃并返回吗？', '确认离开', {
    confirmButtonText: '离开',
    cancelButtonText: '继续编辑',
    type: 'warning',
  })
    .then(() => router.back())
    .catch(() => {})
}
</script>

<style scoped>
/* 隐藏原生文件选择框（点击上传按钮触发） */
.file-input-hidden {
  display: none;
}
/* 城市下拉触发按钮 */
.city-dropdown {
  font-size: 13px;
}
</style>
